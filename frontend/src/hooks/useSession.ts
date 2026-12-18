import { createContext, useContext } from 'react';

export interface Session {
  /** Ferme la session ; absent quand l'instance n'exige pas de clé. */
  logout?: () => Promise<void>;
}

export const SessionContext = createContext<Session>({});

export const useSession = () => useContext(SessionContext);
