import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import * as api from './api';
import EntityExtractionDialog from './EntityExtractionDialog.svelte';

vi.mock('./api', async (importOriginal) => ({
  ...(await importOriginal<typeof import('./api')>()),
  getEntityCensus: vi.fn(),
  startEntityExtraction: vi.fn(),
  setEntitySettings: vi.fn(),
}));

const job = {
  id: 'j1', type: 'ENTITY_EXTRACTION', state: 'QUEUED', createdAt: 't', updatedAt: 't', completed: 0, total: 12, cancelRequested: false,
} as api.JobApiView;
const profiles = [
  { id: 'p1', name: 'Local Llama' },
  { id: 'p2', name: 'Cloud' },
] as api.LlmProfile[];

describe('EntityExtractionDialog', () => {
  beforeEach(() => {
    vi.clearAllMocks();
    vi.mocked(api.getEntityCensus).mockResolvedValue({ toRead: 12, current: 30, skipped: { FAILED_TWICE: 2 }, estimatedCostUsd: 0.4, job: null });
    vi.mocked(api.startEntityExtraction).mockResolvedValue(job);
  });
  afterEach(cleanup);

  const open = (props: Record<string, unknown> = {}) =>
    render(EntityExtractionDialog, {
      collectionId: 'c1', collectionName: 'Letters', profiles, defaultProfileId: 'p2', onClose: vi.fn(), onStarted: vi.fn(), ...props,
    });

  it('dialog shows census and sends approvedUnits', async () => {
    const onStarted = vi.fn();
    open({ onStarted });
    expect((screen.getByLabelText('Profile') as HTMLSelectElement).value).toBe('p2');
    expect(await screen.findByText('12 units will be read.')).toBeTruthy();
    expect(screen.getByText('30 units already have a current extraction.')).toBeTruthy();
    expect(screen.getByText('2 units left out: failed twice')).toBeTruthy();
    expect(screen.getByText('Send up to 12 units to Cloud. Estimated cost: $0.40.')).toBeTruthy();

    await fireEvent.click(screen.getByLabelText('Extract again'));
    await waitFor(() => expect(vi.mocked(api.getEntityCensus)).toHaveBeenLastCalledWith('c1', 'p2', true));
    await screen.findByText('12 units will be read.');
    await fireEvent.click(screen.getByRole('button', { name: 'Start' }));
    await waitFor(() => expect(onStarted).toHaveBeenCalledWith(job));
    expect(vi.mocked(api.startEntityExtraction)).toHaveBeenCalledWith('c1', 'p2', true, 12);
  });

  it('a running job is shown instead of a new start', async () => {
    vi.mocked(api.getEntityCensus).mockResolvedValue({ toRead: 12, current: 0, skipped: {}, estimatedCostUsd: null, job: { ...job, state: 'RUNNING' } });
    const onStarted = vi.fn();
    open({ onStarted });
    expect(await screen.findByText('Extraction is already running in this collection.')).toBeTruthy();
    await fireEvent.click(screen.getByRole('button', { name: 'Show run' }));
    expect(onStarted).toHaveBeenCalledWith(expect.objectContaining({ id: 'j1' }));
    expect(vi.mocked(api.startEntityExtraction)).not.toHaveBeenCalled();
  });

  it('makes the chosen profile the collection default when asked', async () => {
    vi.mocked(api.setEntitySettings).mockResolvedValue({ defaultProfileId: 'p1', version: 8 });
    open({ settingsVersion: 7 });
    await screen.findByText('12 units will be read.');
    expect(screen.queryByLabelText('Make this the collection default')).toBeNull();
    await fireEvent.change(screen.getByLabelText('Profile'), { target: { value: 'p1' } });
    await fireEvent.click(screen.getByLabelText('Make this the collection default'));
    await screen.findByText('12 units will be read.');
    await fireEvent.click(screen.getByRole('button', { name: 'Start' }));
    await waitFor(() => expect(vi.mocked(api.startEntityExtraction)).toHaveBeenCalledWith('c1', 'p1', false, 12));
    expect(vi.mocked(api.setEntitySettings)).toHaveBeenCalledWith('c1', 'p1', 7);
  });

  it('cannot start when nothing needs reading', async () => {
    vi.mocked(api.getEntityCensus).mockResolvedValue({ toRead: 0, current: 3, skipped: {}, estimatedCostUsd: 0, job: null });
    open();
    await screen.findByText('0 units will be read.');
    expect((screen.getByRole('button', { name: 'Start' }) as HTMLButtonElement).disabled).toBe(true);
  });

  it('names the types it reads, including the collection types', async () => {
    open({ ontology: { version: 2, types: [
      { name: 'PERSON', description: 'x', properties: [{ name: 'height', kind: 'NUMBER', unit: 'cm' }] },
      { name: 'COURT_CASE', description: 'Cases', properties: [] },
    ] } });
    expect(screen.getByText('Reads people, organizations, places, events and court case, with the properties defined for them.')).toBeTruthy();
  });

  it('says when current passages were read with earlier definitions', async () => {
    vi.mocked(api.getEntityCensus).mockResolvedValue({ toRead: 0, current: 30, skipped: {}, estimatedCostUsd: 0, job: null, earlierDefinitions: 7 });
    open();
    expect(await screen.findByText(/7 units were read before the current types were saved and keep their earlier values/)).toBeTruthy();
    await fireEvent.click(screen.getByLabelText('Extract again'));
    await waitFor(() => expect(screen.queryByText(/were read before the current types/)).toBeNull());
  });

  it('can open with Extract again chosen and explains what it costs', async () => {
    open({ initialAgain: true });
    expect((screen.getByLabelText('Extract again') as HTMLInputElement).checked).toBe(true);
    expect(screen.getByText(/Reads every passage again, including those already read/)).toBeTruthy();
    await waitFor(() => expect(vi.mocked(api.getEntityCensus)).toHaveBeenLastCalledWith('c1', 'p2', true));
  });
});
