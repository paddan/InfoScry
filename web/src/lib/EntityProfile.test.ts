import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import * as api from './api';
import { ApiError } from './api';
import EntityProfile from './EntityProfile.svelte';

vi.mock('./api', async (importOriginal) => ({
  ...(await importOriginal<typeof import('./api')>()),
  getEntity: vi.fn(),
  reviewClaim: vi.fn(),
}));

const line = (over: Partial<api.EntityLine>): api.EntityLine => ({
  kind: 'RELATION', claimId: 'c', version: 1, documentId: 'd1', documentTitle: 'Interview 12', unitId: 'u1',
  locatorLabel: 'p. 3', excerpt: 'x', status: 'UNREVIEWED', textChanged: false, ...over,
});

const profile: api.EntityProfile = {
  id: 'e1', type: 'PERSON', displayName: 'Anna Berg', version: 1, names: ['A. Berg'], mentionCount: 42, documentCount: 17, toReview: 2,
  timeline: [
    line({ claimId: 'r1', label: 'saw', otherName: 'a man', dateFrom: '1986-02-28', clockFrom: '23:20', status: 'CONFIRMED' }),
    line({ claimId: 'r2', label: 'met', otherName: 'Per Ek' }),
  ],
  connections: [{ entityId: 'e2', name: 'Per Ek', labels: ['met'], sources: 5 }],
  coOccurring: [],
  mentions: [{
    documentId: 'd1',
    documentTitle: 'Interview 12',
    lines: [
      line({ kind: 'MENTION', claimId: 'm1', excerpt: 'Anna Berg said', textChanged: true, revisionId: 'r9', status: 'CONFIRMED', properties: [{ name: 'age', kind: 'NUMBER', unit: 'years', value: '30' }, { name: 'note', kind: 'TEXT', value: 'first' }] }),
      line({ kind: 'MENTION', claimId: 'm2', documentTitle: 'Letter 13', excerpt: 'Anna lived in Bergen', properties: [{ name: 'age', kind: 'NUMBER', unit: 'years', value: '40' }, { name: 'note', kind: 'TEXT', value: 'second' }] }),
    ],
  }],
};

describe('EntityProfile', () => {
  beforeEach(() => {
    vi.clearAllMocks();
    vi.mocked(api.getEntity).mockResolvedValue(profile);
    vi.mocked(api.reviewClaim).mockResolvedValue();
  });
  afterEach(cleanup);

  const open = (props: Record<string, unknown> = {}) =>
    render(EntityProfile, { collectionId: 'c1', entityId: 'e1', canEdit: true, onOpenLine: vi.fn(), onOpenEntity: vi.fn(), onBack: vi.fn(), ...props });

  it('profile shows timeline order and marks unreviewed', async () => {
    open();
    const timeline = await screen.findByRole('list', { name: 'Timeline' });
    const items = Array.from(timeline.querySelectorAll(':scope > li')).map((item) => item.textContent ?? '');
    expect(items[0]).toContain('1986-02-28 23:20');
    expect(items[0]).toContain('saw a man');
    expect(items[1]).toContain('date unknown');
    expect(timeline.querySelectorAll('[aria-label="reviewed"]').length).toBe(1);
    expect(timeline.querySelectorAll('[aria-label="unreviewed"]').length).toBe(1);
    expect(screen.getAllByText('text changed since extraction').length).toBeGreaterThan(0);
  });

  it('compares property values from visible mention lines and links each supporting source', async () => {
    open();
    expect(await screen.findByLabelText('Values to compare')).toBeTruthy();
    expect(screen.getAllByText(/age \(NUMBER, years\)/).length).toBeGreaterThan(0);
    expect(screen.getAllByText('30').length).toBeGreaterThan(0);
    expect(screen.getAllByText('40').length).toBeGreaterThan(0);
    expect(screen.queryByText(/note \(TEXT/)).toBeNull();
    expect(screen.getAllByRole('button', { name: /Interview 12, p\. 3/ }).length).toBeGreaterThan(0);
  });

  it('reviewed only hides unreviewed lines', async () => {
    open();
    await screen.findByRole('list', { name: 'Timeline' });
    await fireEvent.click(screen.getByLabelText('Reviewed only'));
    await waitFor(() => expect(vi.mocked(api.getEntity)).toHaveBeenLastCalledWith('c1', 'e1', true));
  });

  it('shows a readable fallback name for custom entity types', async () => {
    vi.mocked(api.getEntity).mockResolvedValueOnce({ ...profile, type: 'ARTIFACT' });
    open();
    expect(await screen.findByText('· Artifact')).toBeTruthy();
  });

  it('opens a line at its source and revision', async () => {
    const onOpenLine = vi.fn();
    open({ onOpenLine });
    await fireEvent.click((await screen.findAllByRole('button', { name: 'Interview 12, p. 3 (earlier text)' })).at(-1)!);
    expect(onOpenLine).toHaveBeenCalledWith(expect.objectContaining({ claimId: 'm1', revisionId: 'r9' }));
  });

  it('reader sees no review buttons', async () => {
    open({ canEdit: false });
    await screen.findByRole('list', { name: 'Timeline' });
    expect(screen.queryAllByRole('button', { name: /^Confirm/ })).toHaveLength(0);
    expect(screen.queryAllByRole('button', { name: /^Reject/ })).toHaveLength(0);
  });

  it('confirm sends the row version', async () => {
    open();
    await fireEvent.click(await screen.findByRole('button', { name: 'Confirm: met Per Ek' }));
    await waitFor(() =>
      expect(vi.mocked(api.reviewClaim)).toHaveBeenCalledWith('c1', expect.objectContaining({ claimId: 'r2', version: 1 }), 'confirm', undefined),
    );
  });

  it('edit conflict reloads the row', async () => {
    vi.mocked(api.reviewClaim).mockRejectedValueOnce(new ApiError('EDIT_CONFLICT', 'Per changed this in the meantime', 409));
    open();
    await fireEvent.click(await screen.findByRole('button', { name: 'Reject: met Per Ek' }));
    expect(await screen.findByText('Someone changed this; showing the current version.')).toBeTruthy();
    expect(vi.mocked(api.getEntity)).toHaveBeenCalledTimes(2);
  });
});
