import { describe, it, expect, vi, beforeEach } from 'vitest';
import { render, screen, fireEvent, waitFor } from '@testing-library/react';
import { MemoryRouter } from 'react-router-dom';
import { QueryClient, QueryClientProvider } from '@tanstack/react-query';
import '../i18n';
import Ingestion from './Ingestion';

const mockUploadFile = vi.fn();
const mockGetTaskStatus = vi.fn();
const mockGetAllTasks = vi.fn();
const mockGetHistory = vi.fn();
const mockUpdateLifecycle = vi.fn();

vi.mock('../services/api', () => ({
  ingestApi: {
    uploadFile: (...args: unknown[]) => mockUploadFile(...args),
    getTaskStatus: (...args: unknown[]) => mockGetTaskStatus(...args),
    getAllTasks: () => mockGetAllTasks(),
    getHistory: () => mockGetHistory(),
    ingestUrls: vi.fn(),
    cancelTask: vi.fn(),
  },
  datasetApi: {
    getStats: vi.fn().mockResolvedValue({ data: { totalPairs: 0, chunksInStore: 0, avgConfidence: 0, byCategory: {} } }),
    getAllTasks: vi.fn().mockResolvedValue({ data: [] }),
    generate: vi.fn(),
    getTaskStatus: vi.fn(),
    exportDataset: vi.fn(),
  },
  gedApi: {
    updateLifecycle: (...args: unknown[]) => mockUpdateLifecycle(...args),
  },
}));

describe('Ingestion — L1-5 archived re-import & reactivation', () => {
  beforeEach(() => {
    vi.clearAllMocks();
    mockGetHistory.mockResolvedValue({ data: { content: [], totalElements: 0 } });
    mockGetAllTasks.mockResolvedValue({
      data: [
        {
          taskId: 'task-arch-1',
          status: 'PROCESSING',
          files: ['old.pdf'],
          chunksCreated: 0,
          chunksExpected: 0,
          error: null,
          skippedAlreadyPresent: [],
          skippedArchived: [{ fileName: 'old.pdf', sha256: 'sha-archived-123' }],
        },
      ],
    });
    mockGetTaskStatus.mockResolvedValue({
      data: {
        taskId: 'task-arch-1',
        status: 'COMPLETED',
        files: ['old.pdf'],
        chunksCreated: 0,
        chunksExpected: 0,
        error: null,
        skippedAlreadyPresent: [],
        skippedArchived: [{ fileName: 'old.pdf', sha256: 'sha-archived-123' }],
      },
    });
    mockUpdateLifecycle.mockResolvedValue({ data: { sha256: 'sha-archived-123', lifecycle: 'INGESTED' } });
  });

  it('displays archived duplicate notice and reactivates document on click', async () => {
    const qc = new QueryClient({ defaultOptions: { queries: { retry: false } } });
    render(
      <QueryClientProvider client={qc}>
        <MemoryRouter>
          <Ingestion />
        </MemoryRouter>
      </QueryClientProvider>,
    );

    const reactivateBtn = await screen.findByRole('button', { name: /Réactiver|Reactivate/i });
    expect(reactivateBtn).toBeTruthy();

    fireEvent.click(reactivateBtn);

    await waitFor(() => {
      expect(mockUpdateLifecycle).toHaveBeenCalledWith('sha-archived-123', 'INGESTED', 'ui');
    });
  });
});
