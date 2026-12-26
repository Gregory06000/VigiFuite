// Application Android. L'écran qui affiche la page (MainActivity.java) dit ce que le
// téléphone permet et sait ouvrir ses réglages.

const host = globalThis.VigiFuiteAndroid;

/** Vrai dans l'application Android. */
export const android = Boolean(host);

/**
 * Ce qu'Android permet à VigiFuite : afficher ses notifications (notifications),
 * continuer même si on ne l'ouvre plus (unused), vérifier sans retard (battery).
 * S'y ajoute la date de la dernière vérification planifiée (last), ou 0.
 */
export const allowed = () => JSON.parse(host.allowed());

/** Demande une de ces trois autorisations à l'utilisateur. */
export const ask = (what) => host.ask(what);
