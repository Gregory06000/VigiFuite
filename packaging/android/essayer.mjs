// Essaie l'application sur un téléphone émulé, comme le ferait un utilisateur : premier
// lancement, autorisations, fuite apprise application fermée, fichiers, réglages.
//
//   node packaging/android/essayer.mjs dist captures
//
// Il faut Node.js 22, adb et un émulateur démarré et réglé en français. L'essai efface
// les données de VigiFuite qui s'y trouvent.
//
// Sous Android 11 et avant, le navigateur intégré des émulateurs est trop ancien pour
// l'interface. L'essai vérifie alors qu'elle l'annonce, puis se passe d'elle.

import assert from 'node:assert/strict';
import { execFile } from 'node:child_process';
import { mkdir, writeFile } from 'node:fs/promises';
import { createServer } from 'node:http';
import { setTimeout as sleep } from 'node:timers/promises';
import { promisify } from 'node:util';

const [dist, captures] = process.argv.slice(2);
const APP = 'fr.vigifuite.app';
const DAY = 24 * 3600e3;

// --- Téléphone ---

const run = promisify(execFile);
const execute = (command, args, options) => run(command, args, { maxBuffer: 64 << 20, timeout: 120_000, ...options });
const adb = async (...args) => (await execute('adb', args)).stdout;
const shell = (command) => adb('shell', command);
const inApp = (command) => shell(`run-as ${APP} sh -c '${command}'`);

async function write(path, content) {
  const copy = execute('adb', ['shell', `run-as ${APP} sh -c 'mkdir -p $(dirname ${path}); cat > ${path}'`]);
  copy.child.stdin.end(content);
  await copy;
}

/** Attend que check réponde. */
async function until(what, check, seconds = 60) {
  const end = Date.now() + seconds * 1000;
  let error;
  while (Date.now() < end) {
    try {
      const answer = await check();
      if (answer) return answer;
      error = null;
    } catch (e) {
      error = e;
    }
    await sleep(500);
  }
  throw new Error(`toujours pas après ${seconds} s : ${what}${error ? ` (${error.message.slice(0, 300)})` : ''}`);
}

/** Nombre de couleurs au milieu de l'écran : une seule, ou presque, tant que la page n'est pas dessinée. */
async function colors() {
  const { stdout: image } = await execute('adb', ['exec-out', 'screencap'], { encoding: 'buffer' });
  const [width, height] = [image.readUInt32LE(0), image.readUInt32LE(4)];
  const pixels = image.length - 4 * width * height; // après l'en-tête
  const found = new Set();
  for (let y = height >> 2; y < 0.7 * height; y += 5) {
    for (let x = 40; x < width - 40; x += 5) found.add(image.readUInt32LE(pixels + 4 * (y * width + x)));
  }
  return found.size;
}

/** Photographie l'écran. ours : il montre la page de l'application, qu'il faut attendre. */
let shots = 0;
async function shot(name, ours) {
  await sleep(1000); // fin des animations
  if (ours) {
    const start = Date.now();
    await until(`« ${name} » dessinée`, async () => await colors() > 8, 30);
    if (Date.now() - start > 2000) console.log(`  « ${name} » dessinée après ${Math.round((Date.now() - start) / 1000)} s`);
  }
  const { stdout } = await execute('adb', ['exec-out', 'screencap', '-p'], { encoding: 'buffer' });
  shots += 1;
  await writeFile(`${captures}/${String(shots).padStart(2, '0')}-${name}.png`, stdout);
}

/** Affiche ce qui peut expliquer un échec. */
async function explain() {
  await shot('echec').catch(() => {});
  const log = await adb('logcat', '-d', 'VigiFuite:V', 'AndroidRuntime:E', 'DEBUG:F', 'libc:F', 'chromium:E', '*:S').catch(() => '');
  console.log(log.split('\n').slice(-80).join('\n'));
  console.log(`\nTâche planifiée : ${await job().catch((e) => e.message)}`);
  for (const command of [`dumpsys jobscheduler ${APP} | grep -E "^ *(JOB|Registered|Recently|Service)|CheckService"`, `dumpsys activity processes ${APP} | grep -E "ProcessRecord|adj|State"`, 'ps -A -o PID,ARGS | grep vigifuite']) {
    console.log(`\n$ ${command}\n${(await shell(command).catch((e) => e.message)).split('\n').slice(0, 60).join('\n')}`);
  }
  await open();
  const { settings: { welcomed, paused }, services, alerts, monitor } = await api('GET', 'state');
  console.log(JSON.stringify({
    welcomed, paused, monitor,
    services: services.map(({ name, domain, since }) => ({ name, domain, since })),
    alerts: alerts.map(({ subject, past, status, level, detectedAt, reports }) => ({ subject, past, status, level, detectedAt, reports })),
  }, null, 1));
}

/** Ce qui est affiché à l'écran, toutes applications confondues. */
async function screen() {
  await shell('uiautomator dump /sdcard/ecran.xml');
  const xml = await shell('cat /sdcard/ecran.xml');
  const decode = (s) => s.replace(/&#(\d+);/g, (_, n) => String.fromCodePoint(n)).replace(/&(quot|apos|lt|gt|amp);/g, (_, n) => ({ quot: '"', apos: "'", lt: '<', gt: '>', amp: '&' })[n]);
  return [...xml.matchAll(/<node ([^>]*)>/g)].map(([, node]) => {
    const get = (name) => decode(new RegExp(`(?:^| )${name}="([^"]*)"`).exec(node)?.[1] ?? '');
    const [x1, y1, x2, y2] = get('bounds').match(/\d+/g).map(Number);
    return { text: get('text') || get('content-desc'), x: Math.round((x1 + x2) / 2), y: Math.round((y1 + y2) / 2) };
  });
}

const visible = (pattern) => until(`${pattern} à l'écran`, async () => (await screen()).find((e) => pattern.test(e.text)));
const touch = async (pattern) => {
  const { x, y } = await visible(pattern);
  await shell(`input tap ${x} ${y}`);
};
/** Fait défiler l'écran jusqu'à ce texte. */
const reach = (pattern) => until(`${pattern} en faisant défiler`, async () => {
  const found = (await screen()).some((e) => pattern.test(e.text));
  if (!found) await shell('input swipe 500 1500 500 700 400');
  return found;
});
const key = (name) => shell(`input keyevent ${name}`);

const processes = async () => (await shell('ps -A -o ARGS')).split('\n');
const engineRuns = async () => (await processes()).some((p) => p.includes('libvigifuite.so'));
const appRuns = async () => (await processes()).some((p) => p.trim() === APP);
const front = async () => /(?:mResumedActivity|topResumedActivity).*?(\S+)\/\S+ /.exec(await shell('dumpsys activity activities'))?.[1];
/** La vérification prévue. Android liste aussi, plus loin, les dernières tâches terminées. */
const job = async () => (await shell(`dumpsys jobscheduler ${APP}`)).split('Recently completed')[0].match(/Service: fr\.vigifuite\.app\/\.CheckService[\s\S]*?(?=\n\s*\n)/)?.[0];
/** Ferme l'application comme le fait Android quand la mémoire manque. */
const evict = () => until("l'application fermée", async () => {
  await shell(`am kill --user 0 ${APP}`);
  return !await appRuns() && !await engineRuns();
});
const open = () => shell(`am start -W -n ${APP}/.MainActivity`);
/** Revient à l'accueil et attend qu'Android ait arrêté l'écran de l'application. */
async function leave() {
  await key('KEYCODE_HOME');
  await until("l'écran de l'application arrêté", async () => (await shell('dumpsys activity activities')).split('* Hist')
    .some((activity) => activity.includes(`${APP}/.MainActivity`) && activity.includes('state=STOPPED')));
}

// --- Page affichée par l'application ---

/** Se branche sur la page, par le protocole de débogage de Chrome. Renvoie de quoi l'interroger. */
async function connect() {
  const pid = (await shell(`pidof ${APP}`)).trim();
  await adb('forward', 'tcp:9333', `localabstract:webview_devtools_remote_${pid}`);
  const target = (await (await fetch('http://127.0.0.1:9333/json')).json()).find((t) => t.url.startsWith('http://127.0.0.1'));
  if (!target) return null;
  const socket = new WebSocket(target.webSocketDebuggerUrl);
  await new Promise((resolve, reject) => { socket.onopen = resolve; socket.onerror = socket.onclose = () => reject(new Error('débogage refusé')); });
  const waiting = new Map();
  socket.onmessage = ({ data }) => { const m = JSON.parse(data); waiting.get(m.id)?.(m); };
  let id = 0;
  const ask = (expression) => new Promise((resolve, reject) => {
    socket.onclose = () => reject(new Error('page fermée'));
    setTimeout(() => reject(new Error('la page ne répond plus')), 30_000).unref();
    id += 1;
    waiting.set(id, resolve);
    socket.send(JSON.stringify({ id, method: 'Runtime.evaluate', params: { expression, awaitPromise: true, returnByValue: true, userGesture: true } }));
  });
  if ((await ask('document.readyState')).result.result.value === 'complete') return { ask, socket };
  socket.close(); // une page qui se charge peut perdre ce qu'on lui demande
  return null;
}

/**
 * Évalue une expression dans la page. Android remplace parfois celle-ci de lui-même, par
 * exemple s'il manque de mémoire : l'essai se branche alors sur la nouvelle.
 */
let link;
async function page(expression) {
  if (link?.socket.readyState !== WebSocket.OPEN) link = await until("la page de l'application", connect);
  const m = await link.ask(expression);
  if (m.error) throw new Error(m.error.message);
  const { exceptionDetails: failure, result } = m.result;
  if (failure) throw new Error(failure.exception?.description ?? failure.text);
  return result.value;
}

// La page ajoute des espaces insécables et des caractères invisibles : on les ignore.
const plain = "((e) => e.innerText.replace(/\\u2060/g, '').replace(/[\\u00a0\\u202f]/g, ' ').trim())";
const shows = (words) => until(`« ${words} » dans la page`, () => page(`${plain}(document.body).includes(${JSON.stringify(words)})`));
const press = (label) => until(`le bouton « ${label} »`, () => page(`(() => {
  const e = [...document.querySelectorAll('a, button, label')].find((x) => ${plain}(x).startsWith(${JSON.stringify(label)}) && !x.disabled);
  if (e) { e.scrollIntoView({ block: 'center' }); e.click(); }
  return Boolean(e);
})()`));
async function api(method, path, body) {
  const [status, text] = await page(`fetch('/api/${path}', { method: '${method}'${body ? `, headers: { 'Content-Type': 'application/json' }, body: ${JSON.stringify(JSON.stringify(body))}` : ''} })
    .then((r) => r.text().then((t) => [r.status, t]))`);
  assert.ok(status < 300, `${method} ${path} : ${status} ${text}`);
  return text && JSON.parse(text);
}
const allowed = async () => JSON.parse(await page('VigiFuiteAndroid.allowed()'));

// --- Fausse source ---

let articles = '';
function publish(title, data) {
  articles += `<item><title>${title}</title><guid>${title}</guid><pubDate>${new Date().toUTCString()}</pubDate><description>${data}</description></item>`;
}
const source = createServer((request, response) => {
  if (request.url !== '/fuites') response.writeHead(503);
  response.end(`<rss version="2.0"><channel>${articles}</channel></rss>`);
});
await new Promise((resolve) => { source.listen(8790, resolve); });
const settings = [
  'VIGIFUITE_SOURCE_BONJOURLAFUITE=http://127.0.0.1:8790/fuites',
  ...['XPOSEDORNOT', 'ZATAZ', 'BLEEPINGCOMPUTER', 'DATABREACHES'].map((id) => `VIGIFUITE_SOURCE_${id}=http://127.0.0.1:8790/panne`),
]; // Have I Been Pwned reste la vraie : il faut un DNS et des certificats en ordre

/** Fait comme si la dernière vérification datait de la veille. */
async function age() {
  const path = 'no_backup/cache/sources.json';
  const states = JSON.parse(await inApp(`cat ${path}`));
  for (const state of Object.values(states)) {
    for (const date of ['checkedAt', 'triedAt', 'retryAt']) {
      if (state[date]) state[date] = new Date(Date.parse(state[date]) - DAY).toISOString();
    }
  }
  await write(path, JSON.stringify(states));
}

// --- Essai ---

const step = (name) => console.log(`\n• ${name}`);

async function first(modern) {
  step('Première ouverture');
  publish('Mairie de Lyon', 'Noms');
  await write('files/essai.properties', settings.join('\n'));
  await open();
  if (modern) {
    await shows('Soyez prévenu');
    await shot('bienvenue', true);
    for (const name of ['Free', 'Netflix', 'Leboncoin']) {
      await press(name);
      await until(`${name} choisi`, () => page(`[...document.querySelectorAll('.pick[aria-pressed=true]')].some((x) => x.innerText.trim() === '${name}')`));
    }
    await press('Commencer la surveillance');
    if (sdk >= 33) {
      await visible(/envoyer des notifications/);
      await shot('demande-notifications');
      await touch(/^Autoriser$/i);
    }
    await shows('Dernière vérification');
    await until('les notifications autorisées', async () => (await allowed()).notifications);
  } else {
    await visible(/version plus récente du composant/);
    await shot('composant-ancien');
    await write('files/essai.properties', [...settings, 'WEBVIEW=0'].join('\n'));
    await leave();
    await open();
    await api('PATCH', 'settings', { welcomed: true });
  }
  await api('POST', 'services', { name: 'Tartempion', domain: 'tartempion.fr', email: 'alice@exemple.fr' });
  const state = await until('les réponses des sources', async () => {
    const answer = await api('GET', 'state');
    const real = answer.sources.find((s) => s.id === 'hibp');
    // Internet n'est pas toujours prêt juste après le démarrage du téléphone.
    if (real.error) await api('POST', 'check');
    assert.ok(real.count > 500, `Have I Been Pwned : ${real.count} fuites, ${real.error}`);
    return !answer.monitor.running && answer.sources.every((s) => s.checkedAt || s.error) && answer;
  }, 150);
  assert.equal(state.about.protection, 'keystore');
  assert.equal(state.settings.interval, 180);
  if (modern) await shot('tableau-de-bord', true);

  const planned = await until('la tâche planifiée', job);
  assert.match(planned, /interval=\+3h0m0s0ms/);
  assert.match(planned, /PERSISTED/i);
}

async function closed(modern) {
  step('Fuite apprise application fermée');
  await key('KEYCODE_HOME');
  await evict();
  for (const file of ['coffre.json', 'coffre.cle', 'journal.txt']) {
    assert.doesNotMatch(await inApp(`cat no_backup/${file}`), /alice|artempion/, `${file} est lisible`);
  }
  await age();
  publish('Tartempion', 'Mots de passe, adresses e-mail');
  console.log(await shell(`cmd jobscheduler run -f ${APP} 1`));
  await until('la notification', async () => /Fuite de données.{1,4}Tartempion/.test(await shell('dumpsys notification --noredact')));
  await until('le moteur arrêté après la vérification', async () => !await engineRuns());

  await shell('cmd statusbar expand-notifications');
  await visible(/Fuite de données.{1,4}Tartempion/);
  await shot('notification');
  await touch(/Fuite de données.{1,4}Tartempion/);
  await until("la page de l'alerte", () => page("location.hash.startsWith('#/alertes/')"));
  if (modern) {
    await shows('Tartempion');
    await shot('alerte', true);
  }
}

/** Exporte la liste, puis la réimporte. evicted : Android ferme l'application pendant que l'on choisit le fichier. */
async function files(label, extension, evicted) {
  step(`Export et import en ${extension}${evicted ? ', application fermée pendant le choix du fichier' : ''}`);
  await page("location.hash = '#/services'");
  if (!await page("Boolean(document.getElementById('export-titre'))")) await press('Exporter');
  await press(label);
  await visible(/^Enregistrer$/i);
  await shot(`enregistrer-${extension}`);
  if (evicted) await evict();
  await touch(/^Enregistrer$/i);
  const name = await until('le fichier enregistré', async () => (await shell('ls /sdcard/Download')).split(/\s*\n/).find((f) => f.endsWith(`.${extension}`)));
  assert.match(await until('le contenu du fichier', () => shell(`cat "/sdcard/Download/${name}"`)), /tartempion\.fr/);

  const { services } = await api('GET', 'state');
  await api('DELETE', `services/${services.find((s) => s.name === 'Netflix').id}`);
  await press('Importer');
  const exact = new RegExp(`^${name.replaceAll('.', '\\.')}$`); // l'aperçu porte aussi ce nom
  await visible(exact);
  await shot(`choisir-${extension}`);
  if (evicted) await evict();
  await touch(exact);
  await shows(`dans ${name}`);
  await shot(`apercu-${extension}`, true);
  await press('Importer 4');
  await shows('1 service ajouté');
  await shot(`import-${extension}`, true);
}

async function permissions() {
  step("Réglages d'Android");
  await page("location.hash = '#/reglages'");
  await press('Lever la limite');
  await visible(/arrière-plan/);
  await shot('demande-batterie');
  await touch(/^Autoriser$/i);
  await until('les vérifications sans limite', async () => (await allowed()).battery);

  assert.equal((await allowed()).unused, sdk < 31);
  if (sdk >= 31) {
    await press('Ouvrir la page');
    await until("les paramètres d'Android", async () => await front() === 'com.android.settings');
    const option = /^(Gérer|Suspendre) .*inutilisée$/; // son nom dépend de la version d'Android
    await reach(option);
    await shot('parametres');
    console.log(`  Android nomme cette option « ${(await visible(option)).text} »`);
    await touch(option);
    await key('KEYCODE_BACK');
    await until("la mise en pause évitée", async () => (await allowed()).unused);
  }
  await until('des lignes à jour', () => page("document.querySelectorAll('.task[data-level=\"0\"]').length === 3"));
  await page("document.getElementById('arriere-plan').scrollIntoView()");
  await shot('arriere-plan', true);
}

async function navigation() {
  step('Retour, liens, rotation et thème sombre');
  await page("location.hash = '#/fiches'");
  await shows('Fiches pratiques');
  await page("location.hash = '#/reglages'");
  await key('KEYCODE_BACK');
  await until('le retour aux fiches', () => page("location.hash === '#/fiches'"));

  await page("location.hash = '#/reglages'");
  await press('Obtenir une clé');
  await until('le navigateur du téléphone', async () => await front() !== APP);
  await until("le retour dans l'application", async () => {
    await key('KEYCODE_BACK'); // plusieurs fois, si le navigateur a suivi une redirection
    await sleep(1500);
    return await front() === APP;
  });

  await page("location.hash = '#/reglages'"); // un « retour » de trop a pu changer de page
  await shell('cmd uimode night yes');
  await until('la même page en sombre', () => page("location.hash === '#/reglages' && matchMedia('(prefers-color-scheme: dark)').matches"));
  await page("location.hash = '#/'");
  await shot('sombre', true);
  await shell('cmd uimode night no');
  await until('la page de nouveau claire', () => page("matchMedia('(prefers-color-scheme: light)').matches"));
}

async function killed() {
  step('Moteur arrêté par Android');
  const before = await page('location.origin');
  await sleep(10_000);
  await shell('su 0 kill -9 $(pidof libvigifuite.so)');
  await until('un nouveau moteur', async () => await page('location.origin') !== before);
  await until('la page de nouveau en ordre', () => page("fetch('/api/state').then((r) => r.ok)"));
  await api('PATCH', 'settings', { paused: true });
  await until('la tâche annulée', async () => !await job());
}

async function final(modern) {
  step('Version à distribuer');
  await adb('uninstall', APP);
  await adb('install', `${dist}/VigiFuite-Android.apk`);
  await open();
  await visible(modern ? /Soyez prévenu/ : /version plus récente du composant/);
  await shot('version-finale');
  await assert.rejects(inApp('ls'), /not debuggable/);
}

assert.match(await shell('getprop ro.kernel.qemu; getprop ro.boot.qemu; getprop ro.hardware'), /^(1|redroid)$/m, "l'essai est réservé aux émulateurs");
const sdk = Number(await shell('getprop ro.build.version.sdk'));
const browser = Number(/\(name, version\): \([^,]+, (\d+)/.exec(await shell('dumpsys webviewupdate'))?.[1]);
console.log(`Android ${(await shell('getprop ro.build.version.release')).trim()}, navigateur intégré ${browser}, ${(await shell('getprop ro.product.cpu.abilist')).trim()}`);
const modern = browser >= 92;
await mkdir(captures, { recursive: true });
await adb('uninstall', APP).catch(() => {});
await adb('install', `${dist}/VigiFuite-Android-essai.apk`);
await adb('reverse', 'tcp:8790', 'tcp:8790');
await adb('logcat', '-c').catch(() => {}); // parfois refusé par Android 8
try {
  await first(modern);
  await closed(modern);
  if (modern) {
    await files('Fichier VigiFuite', 'json', false);
    await files('Tableur', 'csv', true);
    await permissions();
    await navigation();
  }
  await killed();
  await final(modern);
  console.log('\nTout fonctionne.');
} catch (error) {
  await explain().catch((e) => console.log(e.message));
  throw error;
} finally {
  source.close();
}
process.exit();
