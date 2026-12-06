import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import * as api from './api';
import EntitiesPanel from './EntitiesPanel.svelte';

vi.mock('./api', async (importOriginal) => ({
  ...(await importOriginal<typeof import('./api')>()),
  listEntities: vi.fn(),
  getEntityReview: vi.fn(),
  getEntity: vi.fn(),
}));

const anna: api.EntityListRow = { id: 'e1', type: 'PERSON', displayName: 'Anna Berg', mentions: 42, documents: 17, toReview: 3 };

describe('EntitiesPanel', () => {
  beforeEach(() => {
    vi.clearAllMocks();
    vi.mocked(api.listEntities).mockResolvedValue({ rows: [anna], total: 1 });
    vi.mocked(api.getEntityReview).mockResolvedValue({ names: [], outdated: [] });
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
});
