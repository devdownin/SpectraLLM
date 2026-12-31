import { useState } from 'react';
import type { FC, FormEvent } from 'react';
import { useTranslation } from 'react-i18next';
import { authApi } from '../services/api';
import { apiErrorStatus } from '../lib/apiError';
import { useFocusTrap } from '../hooks/useFocusTrap';
import { Button, Field, Input } from './ui';

interface LoginScreenProps {
  /** Session expirée en cours de travail : la page reste derrière, intacte. */
  expired?: boolean;
  onSuccess: () => void;
}

/** Échange la clé API contre une session. La clé n'est ni stockée ni conservée après l'envoi. */
const LoginScreen: FC<LoginScreenProps> = ({ expired = false, onSuccess }) => {
  const { t } = useTranslation();
  // Passe devant le piège d'un dialogue resté ouvert quand la session expire.
  const trapRef = useFocusTrap<HTMLDivElement>(true);
  const [key, setKey] = useState('');
  const [error, setError] = useState<string | null>(null);
  const [loading, setLoading] = useState(false);

  const submit = async (event: FormEvent) => {
    event.preventDefault();
    const trimmed = key.trim();
    if (!trimmed || loading) return;
    setLoading(true);
    setError(null);
    try {
      await authApi.login(trimmed);
      setKey('');
      onSuccess();
    } catch (err) {
      const status = apiErrorStatus(err);
      setError(t(status === 401 ? 'auth.invalid' : status === 403 ? 'auth.originRefused' : 'auth.failed'));
    } finally {
      setLoading(false);
    }
  };

  return (
    <div
      ref={trapRef}
      tabIndex={-1}
      role="dialog"
      aria-modal="true"
      aria-labelledby="login-title"
      className="fixed inset-0 z-[100] bg-background flex items-center justify-center p-4 overflow-y-auto"
    >
      <form
        onSubmit={submit}
        className="w-full max-w-sm rounded-xl border border-outline-variant bg-surface-container p-6 space-y-5"
      >
        <div className="space-y-1.5">
          <p className="text-[13px] text-on-surface-variant">Argos RAG</p>
          <h1 id="login-title" className="text-xl font-semibold text-on-surface">
            {t(expired ? 'auth.expiredTitle' : 'auth.title')}
          </h1>
          <p className="text-[13px] text-on-surface-variant leading-relaxed">
            {t(expired ? 'auth.expiredHint' : 'auth.hint')}
          </p>
        </div>
        <Field label={t('auth.key')} description={t('auth.keyHint')} error={error}>
          {(props) => (
            <Input
              {...props}
              type="password"
              name="spectra-api-key"
              autoComplete="current-password"
              autoFocus
              value={key}
              onChange={(e) => { setKey(e.target.value); setError(null); }}
            />
          )}
        </Field>
        <Button type="submit" size="lg" className="w-full" loading={loading} disabled={!key.trim()}>
          {t('auth.submit')}
        </Button>
      </form>
    </div>
  );
};

export default LoginScreen;
