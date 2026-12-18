/**
 * Signaux de session, échangés entre la couche HTTP (hors React) et l'écran de connexion.
 * La clé API n'y passe jamais : elle n'est envoyée qu'une fois, puis oubliée.
 */
const UNAUTHORIZED = 'spectra:unauthorized';
const RESTORED = 'spectra:session-restored';

function subscribe(event: string, listener: () => void) {
  window.addEventListener(event, listener);
  return () => window.removeEventListener(event, listener);
}

/** Une requête a reçu 401 : la session a expiré, ou l'API a redémarré. */
export const notifyUnauthorized = () => { window.dispatchEvent(new Event(UNAUTHORIZED)); };
export const onUnauthorized = (listener: () => void) => subscribe(UNAUTHORIZED, listener);

/** L'utilisateur s'est reconnecté sans quitter la page. */
export const notifySessionRestored = () => { window.dispatchEvent(new Event(RESTORED)); };
export const onSessionRestored = (listener: () => void) => subscribe(RESTORED, listener);
