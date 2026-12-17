import { beforeEach, expect, it, vi } from 'vitest';
import { render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import i18n from '../i18n';
import { RankingSignalsEditor } from './RankingSignalsEditor';
import type { IngestedFile } from '../types/api';

const updateRanking = vi.hoisted(() => vi.fn());
vi.mock('../services/api', () => ({ gedApi: { updateRanking } }));

beforeEach(async () => {
  await i18n.changeLanguage('en');
  updateRanking.mockReset().mockResolvedValue({ data: {} });
});

const doc = (over: Partial<IngestedFile> = {}): IngestedFile => ({
  sha256: 'abc', fileName: 'proc.pdf', format: 'pdf', ingestedAt: '2026-01-01T00:00:00Z', chunksCreated: 3,
  lifecycle: 'QUALIFIED', version: 1, tags: [], qualityScore: null, collectionName: null, ...over,
});

const show = (d: IngestedFile) => render(
  <QueryClientProvider client={new QueryClient()}><RankingSignalsEditor doc={d} /></QueryClientProvider>,
);

it('saves the three signals, null meaning unset', async () => {
  show(doc());
  const save = screen.getByRole('button', { name: 'Save' });
  expect(save).toBeDisabled();
  const user = userEvent.setup();
  await user.selectOptions(screen.getByLabelText('Current version'), 'true');
  await user.selectOptions(screen.getByLabelText('Status'), 'APPROVED');
  await user.click(save);
  await waitFor(() => expect(updateRanking).toHaveBeenCalledWith('abc', {
    currentVersion: true, effectiveDate: null, approvalStatus: 'APPROVED',
  }));
});

it('shows values set from Désherber and can clear them', async () => {
  show(doc({ currentVersion: false, versionFamily: 'cleaning:s1:7', effectiveDate: '2025-03-01', approvalStatus: 'DRAFT' }));
  expect(screen.getByText('Set from Désherber')).toBeInTheDocument();
  expect(screen.getByLabelText('Effective date')).toHaveValue('2025-03-01');
  const user = userEvent.setup();
  await user.selectOptions(screen.getByLabelText('Current version'), '');
  await user.clear(screen.getByLabelText('Effective date'));
  await user.click(screen.getByRole('button', { name: 'Save' }));
  await waitFor(() => expect(updateRanking).toHaveBeenCalledWith('abc', {
    currentVersion: null, effectiveDate: null, approvalStatus: 'DRAFT',
  }));
});
