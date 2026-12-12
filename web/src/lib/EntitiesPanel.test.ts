import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import * as api from './api';
import { ApiError } from './api';
import EntitiesPanel from './EntitiesPanel.svelte';

vi.mock('./api', async (importOriginal) => ({
  ...(await importOriginal<typeof import('./api')>()),
  listEntities: vi.fn(),
  getEntityReview: vi.fn(),
  getEntity: vi.fn(),
  getEntityOntology: vi.fn(),
  putEntityOntology: vi.fn(),
  listLlmProfiles: vi.fn(),
  getEntitySettings: vi.fn(),
  getEntityCensus: vi.fn(),
}));

const anna: api.EntityListRow = { id: 'e1', type: 'PERSON', displayName: 'Anna Berg', mentions: 42, documents: 17, toReview: 3 };

describe('EntitiesPanel', () => {
  beforeEach(() => {
    vi.clearAllMocks();
    vi.mocked(api.listEntities).mockResolvedValue({ rows: [anna], total: 1 });
    vi.mocked(api.getEntityReview).mockResolvedValue({ names: [], outdated: [] });
    vi.mocked(api.getEntityOntology).mockResolvedValue({ version: 3, types: [{ name: 'PERSON', description: 'A person', properties: [] }, { name: 'ARTIFACT', description: 'An artifact', properties: [] }] });
    vi.mocked(api.putEntityOntology).mockResolvedValue({ version: 4, types: [{ name: 'PERSON', description: 'A person', properties: [] }, { name: 'ARTIFACT', description: 'An artifact', properties: [] }] });
  });
  afterEach(cleanup);

  const open = (props: Record<string, unknown> = {}) =>
    render(EntitiesPanel, { collectionId: 'c1', collectionName: 'Letters', canEdit: true, onOpenLine: vi.fn(), ...props });

  it('lists entities with counts and filters by type', async () => {
    open();
    expect(await screen.findByRole('button', { name: 'Anna Berg' })).toBeTruthy();
    expect(screen.getByText('42 mentions · 17 documents · 3 to review')).toBeTruthy();

    await fireEvent.change(screen.getByLabelText('Type'), { target: { value: 'PLACE' } });
    await waitFor(() =>
      expect(vi.mocked(api.listEntities)).toHaveBeenCalledWith('c1', expect.objectContaining({ type: 'PLACE' })),
    );
  });

  it('a reader is not offered extraction', async () => {
    open({ canEdit: false });
    await screen.findByRole('button', { name: 'Anna Berg' });
    expect(screen.queryByRole('button', { name: 'Extract people, places and events…' })).toBeNull();
  });

  it('offers custom ontology types in the type filter', async () => {
    open();
    const filter = await screen.findByLabelText('Type');
    await waitFor(() => expect(filter.querySelector('option[value="ARTIFACT"]')).toBeTruthy());
  });

  it('shows the editor what is extracted and opens Extract again after saving types', async () => {
    vi.mocked(api.listLlmProfiles).mockResolvedValue({ profiles: [{ id: 'p1', name: 'Cloud', enabled: true }] } as unknown as Awaited<ReturnType<typeof api.listLlmProfiles>>);
    vi.mocked(api.getEntitySettings).mockResolvedValue({ defaultProfileId: 'p1', version: 3 });
    vi.mocked(api.getEntityCensus).mockResolvedValue({ toRead: 4, current: 0, skipped: {}, estimatedCostUsd: 0.1, job: null });
    open();
    await waitFor(() => expect(screen.getByText(/People, Organizations, Places, Events, Artifact/)).toBeTruthy());
    await fireEvent.click(screen.getByRole('button', { name: 'Edit types and properties' }));
    await fireEvent.click(screen.getByRole('button', { name: 'Save types' }));
    await fireEvent.click(await screen.findByRole('button', { name: 'Extract again…' }));
    const again = (await screen.findByLabelText('Extract again')) as HTMLInputElement;
    expect(again.checked).toBe(true);
    expect(screen.getByText(/Reads people, organizations, places, events and artifact\./)).toBeTruthy();
  });

  it('labels collection types readably in the type filter', async () => {
    open();
    const filter = await screen.findByLabelText('Type');
    await waitFor(() => expect(filter.querySelector('option[value="ARTIFACT"]')?.textContent).toBe('Artifact'));
  });

  it('loads collection-specific ontology when the collection changes', async () => {
    const first = open();
    vi.mocked(api.getEntityOntology).mockImplementation(async (id) => id === 'c2'
      ? { version: 8, types: [{ name: 'VEHICLE', description: 'Vehicle', properties: [] }] }
      : { version: 3, types: [{ name: 'PERSON', description: 'A person', properties: [] }] });
    await first.rerender({ collectionId: 'c2', collectionName: 'Other', canEdit: true, onOpenLine: vi.fn() });
    await waitFor(() => expect(vi.mocked(api.getEntityOntology)).toHaveBeenLastCalledWith('c2'));
    await waitFor(() => expect(screen.getByLabelText('Type').querySelector('option[value="VEHICLE"]')).toBeTruthy());
  });

  it('clears and disables old ontology definitions while a new collection is loading', async () => {
    let finish!: (value: api.EntityOntology) => void;
    const first = open();
    vi.mocked(api.getEntityOntology).mockImplementation(async (id) => id === 'c2'
      ? new Promise((resolve) => { finish = resolve; })
      : { version: 3, types: [{ name: 'ARTIFACT', description: 'Old collection type', properties: [] }] });
    await first.rerender({ collectionId: 'c2', collectionName: 'Other', canEdit: true, onOpenLine: vi.fn() });
    expect((screen.getByRole('button', { name: 'Edit types and properties' }) as HTMLButtonElement).disabled).toBe(true);
    expect(screen.queryByText('Old collection type')).toBeNull();
    finish({ version: 1, types: [{ name: 'VEHICLE', description: 'New collection type', properties: [] }] });
    await waitFor(() => expect(screen.getByLabelText('Type').querySelector('option[value="VEHICLE"]')).toBeTruthy());
  });

  it('shows readers the types without the editor', async () => {
    open({ canEdit: false });
    await screen.findByRole('button', { name: 'Anna Berg' });
    await waitFor(() => expect(screen.getByText('An artifact')).toBeTruthy());
    expect(screen.queryByRole('button', { name: 'Edit types and properties' })).toBeNull();
  });
});
