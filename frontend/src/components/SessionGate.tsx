import { useCallback, useEffect, useMemo, useState } from 'react';
import type { FC, ReactNode } from 'react';
import { useQueryClient } from '@tanstack/react-query';
import { authApi } from '../services/api';
import { notifySessionRestored, onUnauthorized } from '../lib/session';
import { SessionContext } from '../hooks/useSession';
import LoginScreen from './LoginScreen';

/**
 * - `checking` : rien n'est monté, sinon chaque page lancerait des requêtes vouées au 401 ;
 * - `locked`   : connexion demandée, rien n'est monté ;
 * - `expired`  : session perdue en route, la page reste montée (saisie en cours) mais masquée ;
 * - `open`     : session valide, ou instance sans clé.
 */
type Phase = 'checking' | 'locked' | 'expired' | 'open';

const SessionGate: FC<{ children: ReactNode }> = ({ children }) => {
  const queryClient = useQueryClient();
  const [phase, setPhase] = useState<Phase>('checking');
  const [required, setRequired] = useState(false);

  useEffect(() => {
    let active = true;
    const check = async (whenLocked: Phase) => {
      try {
        const { data } = await authApi.getStatus();
        if (!active) return;
        setRequired(data.required === true);
        const locked = data.required === true && data.authenticated === false;
        setPhase((current) => (locked ? (current === 'locked' ? current : whenLocked) : 'open'));
      } catch {
        // API injoignable : l'application sait l'afficher. Un 401 ultérieur ramènera ici.
        if (active) setPhase((current) => (current === 'checking' ? 'open' : current));
      }
    };
    void check('locked');
    // Un 401 isolé ne suffit pas à déconnecter : seul l'état de la session fait foi.
    const unsubscribe = onUnauthorized(() => { void check('expired'); });
    return () => { active = false; unsubscribe(); };
  }, []);

  const unlock = () => {
    setRequired(true);
    setPhase('open');
    if (phase === 'expired') {
      void queryClient.invalidateQueries();
      notifySessionRestored();
    }
  };

  const logout = useCallback(async () => {
    await authApi.logout();
    queryClient.clear();
    setPhase('locked');
  }, [queryClient]);

  const session = useMemo(() => (required ? { logout } : {}), [required, logout]);

  if (phase === 'checking') return <div aria-busy="true" className="min-h-screen bg-background" />;
  return (
    <SessionContext.Provider value={session}>
      {phase !== 'locked' && <div inert={phase === 'expired'}>{children}</div>}
      {(phase === 'locked' || phase === 'expired') && (
        <LoginScreen expired={phase === 'expired'} onSuccess={unlock} />
      )}
    </SessionContext.Provider>
  );
};

export default SessionGate;
