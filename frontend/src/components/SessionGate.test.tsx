import { describe, it, expect, vi, beforeEach } from 'vitest';
import { act, render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import '../i18n';
import i18n from 'i18next';
import SessionGate from './SessionGate';
import { notifyUnauthorized, onSessionRestored } from '../lib/session';
import { useSession } from '../hooks/useSession';

const api = vi.hoisted(() => ({ getStatus: vi.fn(), login: vi.fn(), logout: vi.fn() }));
vi.mock('../services/api', () => ({ authApi: api }));

const status = (required: boolean, authenticated: boolean) => ({ data: { required, authenticated } });

function Page() {
  const { logout } = useSession();
  return (
    <div>
      <input aria-label="brouillon" />
      {logout && <button onClick={() => { void logout(); }}>quitter</button>}
    </div>
  );
}

function renderGate() {
  return render(
    <QueryClientProvider client={new QueryClient()}>
      <SessionGate><Page /></SessionGate>
    </QueryClientProvider>,
  );
}

beforeEach(() => {
  vi.resetAllMocks();
  localStorage.clear();
  void i18n.changeLanguage('fr');
});

describe('SessionGate', () => {
  it("laisse passer sans rien demander quand l'instance n'a pas de clé", async () => {
    api.getStatus.mockResolvedValue(status(false, true));
    renderGate();
    expect(await screen.findByLabelText('brouillon')).toBeInTheDocument();
    expect(screen.queryByRole('dialog')).toBeNull();
    expect(screen.queryByText('quitter')).toBeNull();
  });

  it("demande la clé avant de monter l'application, sans la stocker", async () => {
    api.getStatus.mockResolvedValue(status(true, false));
    api.login.mockRejectedValueOnce({ response: { status: 401 } }).mockResolvedValueOnce({});
    renderGate();
    const field = await screen.findByLabelText('Clé API');
    expect(screen.queryByLabelText('brouillon')).toBeNull();
    expect(field).toHaveAttribute('type', 'password');

    await userEvent.type(field, 'mauvaise{Enter}');
    expect(await screen.findByRole('alert')).toHaveTextContent('Clé refusée');

    await userEvent.clear(field);
    await userEvent.type(field, '  la-cle  {Enter}');
    expect(await screen.findByLabelText('brouillon')).toBeInTheDocument();
    expect(api.login).toHaveBeenLastCalledWith('la-cle');
    expect(JSON.stringify({ ...localStorage, ...sessionStorage })).not.toContain('la-cle');
  });

  it('conserve la page et la saisie quand la session expire', async () => {
    api.getStatus.mockResolvedValueOnce(status(true, true)).mockResolvedValue(status(true, false));
    api.login.mockResolvedValue({});
    const restored = vi.fn();
    const unsubscribe = onSessionRestored(restored);
    renderGate();
    await userEvent.type(await screen.findByLabelText('brouillon'), 'texte en cours');

    act(() => notifyUnauthorized());
    await userEvent.type(await screen.findByLabelText('Clé API'), 'la-cle{Enter}');

    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull());
    expect(screen.getByLabelText('brouillon')).toHaveValue('texte en cours');
    expect(restored).toHaveBeenCalledTimes(1);
    unsubscribe();
  });

  it('ignore un 401 isolé quand la session est toujours valide', async () => {
    api.getStatus.mockResolvedValue(status(true, true));
    renderGate();
    await screen.findByLabelText('brouillon');
    act(() => notifyUnauthorized());
    await waitFor(() => expect(api.getStatus).toHaveBeenCalledTimes(2));
    expect(screen.queryByRole('dialog')).toBeNull();
  });

  it("affiche l'application quand l'API est injoignable", async () => {
    api.getStatus.mockRejectedValue(new Error('réseau'));
    renderGate();
    expect(await screen.findByLabelText('brouillon')).toBeInTheDocument();
  });

  it('se déconnecte et démonte la page', async () => {
    api.getStatus.mockResolvedValue(status(true, true));
    api.logout.mockResolvedValue({});
    renderGate();
    await userEvent.click(await screen.findByText('quitter'));
    expect(await screen.findByLabelText('Clé API')).toBeInTheDocument();
    expect(screen.queryByLabelText('brouillon')).toBeNull();
  });
});
