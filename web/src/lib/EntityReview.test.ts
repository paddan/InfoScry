import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import * as api from './api';
import EntityReview from './EntityReview.svelte';

vi.mock('./api', async (importOriginal) => ({
  ...(await importOriginal<typeof import('./api')>()),
  getEntityReview: vi.fn(),
  acceptEntityName: vi.fn(),
  decideEntityProposal: vi.fn(),
  keepOutdatedClaim: vi.fn(),
  discardOutdatedClaim: vi.fn(),
}));

const claim: api.EntityLine = {
  kind: 'MENTION', claimId: 'old', version: 4, documentId: 'd1', documentTitle: 'Memo 7', unitId: 'u1', locatorLabel: 'p. 2',
  excerpt: 'Anna Berg', status: 'OUTDATED', textChanged: true, otherName: 'Anna Berg',
};
const queue: api.EntityReviewQueue = {
  names: [{
    type: 'PERSON', matchKey: 'anna berg', name: 'Anna Berg',
    proposals: [{ entityA: 'a', nameA: 'Anna Berg', documentsA: 3, entityB: 'b', nameB: 'Anna Berg', documentsB: 1, version: 2 }],
  }],
  outdated: [{ claim, newClaims: [] }],
};

describe('EntityReview', () => {
  beforeEach(() => {
    vi.clearAllMocks();
    vi.mocked(api.getEntityReview).mockResolvedValue(queue);
    vi.mocked(api.acceptEntityName).mockResolvedValue(1);
    vi.mocked(api.keepOutdatedClaim).mockResolvedValue();
  });
  afterEach(cleanup);

  const open = (props: Record<string, unknown> = {}) =>
    render(EntityReview, { collectionId: 'c1', canEdit: true, onOpenLine: vi.fn(), onChanged: vi.fn(), ...props });

  it('accepts all same-name proposals and keeps an outdated claim with its version', async () => {
    open();
    await fireEvent.click(await screen.findByRole('button', { name: 'Accept all for Anna Berg' }));
    await waitFor(() => expect(vi.mocked(api.acceptEntityName)).toHaveBeenCalledWith('c1', 'PERSON', 'anna berg'));
    await fireEvent.click(await screen.findByRole('button', { name: 'Keep Anna Berg' }));
    await waitFor(() =>
      expect(vi.mocked(api.keepOutdatedClaim)).toHaveBeenCalledWith('c1', expect.objectContaining({ claimId: 'old', version: 4 })),
    );
  });

  it('reader sees no review buttons', async () => {
    open({ canEdit: false });
    await screen.findByText('Source text changed');
    expect(screen.queryByRole('button', { name: /^Accept/ })).toBeNull();
    expect(screen.queryByRole('button', { name: /^Keep/ })).toBeNull();
  });
});
