<script lang="ts">
  import {
    acceptEntityName,
    ApiError,
    decideEntityProposal,
    discardOutdatedClaim,
    getEntityReview,
    keepOutdatedClaim,
    type EntityLine,
    type EntityReviewQueue,
    type ProposalLine,
  } from './api';

  export let collectionId: string;
  export let canEdit = false;
  export let onOpenLine: (line: EntityLine) => void;
  export let onChanged: () => void = () => {};

  let queue: EntityReviewQueue | null = null;
  let loadError: string | null = null;
  let notice: string | null = null;
  let error: string | null = null;
  let busy = false;
  let loaded = '';

  $: if (collectionId !== loaded) {
    loaded = collectionId;
    void load();
  }

  async function load(): Promise<void> {
    loadError = null;
    try {
      queue = await getEntityReview(collectionId);
    } catch (failure) {
      loadError = describe(failure);
    }
  }

  async function act(action: () => Promise<unknown>): Promise<void> {
    busy = true;
    notice = null;
    error = null;
    try {
      await action();
      onChanged();
    } catch (failure) {
      if (failure instanceof ApiError && failure.code === 'EDIT_CONFLICT') notice = 'Someone changed this; showing the current version.';
      else error = describe(failure);
    } finally {
      await load();
      busy = false;
    }
  }

  const acceptName = (type: Parameters<typeof acceptEntityName>[1], matchKey: string) => act(() => acceptEntityName(collectionId, type, matchKey));
  const decide = (proposal: ProposalLine, accept: boolean) => act(() => decideEntityProposal(collectionId, proposal, accept));
  const keep = (line: EntityLine) => act(() => keepOutdatedClaim(collectionId, line));
  const discard = (line: EntityLine) => act(() => discardOutdatedClaim(collectionId, line));

  function nameOf(line: EntityLine): string {
    return line.otherName ?? line.label ?? line.excerpt;
  }

  function describe(failure: unknown): string {
    if (failure instanceof ApiError) return failure.message;
    return failure instanceof Error ? failure.message : 'Something went wrong.';
  }
</script>

<section class="review" aria-labelledby="entity-review-heading">
  <h2 id="entity-review-heading">To review</h2>
  {#if notice !== null}<p role="status" class="notice">{notice}</p>{/if}
  {#if error !== null}<p role="alert">{error}</p>{/if}
  {#if loadError !== null}
    <p role="alert">{loadError}</p>
  {:else if queue === null}
    <p role="status">Loading…</p>
  {:else}
    <h3>Same name in different documents</h3>
    {#if queue.names.length === 0}
      <p class="hint">No same-name proposals.</p>
    {:else}
      <ul>
        {#each queue.names as group (`${group.type}|${group.matchKey}`)}
          <li>
            <strong>{group.name}</strong>
            <span class="hint">{group.proposals.length} {group.proposals.length === 1 ? 'proposal' : 'proposals'}</span>
            {#if canEdit}
              <button type="button" disabled={busy} aria-label={`Accept all for ${group.name}`} onclick={() => acceptName(group.type, group.matchKey)}>Accept all</button>
            {/if}
            <ul>
              {#each group.proposals as proposal (`${proposal.entityA}|${proposal.entityB}`)}
                <li>
                  {proposal.nameA} <span class="hint">({proposal.documentsA} docs)</span> and {proposal.nameB}
                  <span class="hint">({proposal.documentsB} docs)</span>
                  {#if canEdit}
                    <button type="button" disabled={busy} aria-label={`Accept: ${proposal.nameA} and ${proposal.nameB} are the same`} onclick={() => decide(proposal, true)}>Same</button>
                    <button type="button" disabled={busy} aria-label={`Reject: ${proposal.nameA} and ${proposal.nameB} are different`} onclick={() => decide(proposal, false)}>Different</button>
                  {/if}
                </li>
              {/each}
            </ul>
          </li>
        {/each}
      </ul>
    {/if}

    <h3>Source text changed</h3>
    {#if queue.outdated.length === 0}
      <p class="hint">No claims wait on changed text.</p>
    {:else}
      <ul>
        {#each queue.outdated as item (item.claim.claimId)}
          <li>
            <strong>{nameOf(item.claim)}</strong> “{item.claim.excerpt}”
            <button type="button" class="link" onclick={() => onOpenLine(item.claim)}>{item.claim.documentTitle}, {item.claim.locatorLabel}</button>
            {#if item.newClaims.length > 0}
              <span class="hint">Now read as: {item.newClaims.map(nameOf).join(', ')}</span>
            {/if}
            {#if canEdit}
              <button type="button" disabled={busy} aria-label={`Keep ${nameOf(item.claim)}`} onclick={() => keep(item.claim)}>Keep</button>
              <button type="button" disabled={busy} aria-label={`Discard ${nameOf(item.claim)}`} onclick={() => discard(item.claim)}>Discard</button>
            {/if}
          </li>
        {/each}
      </ul>
    {/if}
  {/if}
</section>

<style>
  .review { display: grid; gap: 0.55rem; }
  h2 { margin: 0; font-size: 1.1rem; }
  h3 { margin: 0.6rem 0 0; font-size: 0.95rem; }
  p { margin: 0; }
  ul { display: grid; gap: 0.4rem; margin: 0; padding-left: 1rem; }
  button { margin-left: 0.3rem; padding: 0.1rem 0.45rem; font-size: 0.8rem; }
  .hint { color: #929997; font-size: 0.82rem; }
  .notice { color: #d8a657; }
  button.link { border: 0; background: none; padding: 0; color: #c4a77d; text-decoration: underline; cursor: pointer; font: inherit; font-size: 0.85rem; }
</style>
