<script lang="ts">
  import { ApiError, getEntity, reviewClaim, type ClaimDecision, type EntityLine, type EntityProfile, type EntityType } from './api';
  import EntityLineView from './EntityLineView.svelte';

  export let collectionId: string;
  export let entityId: string;
  export let canEdit = false;
  export let onOpenLine: (line: EntityLine) => void;
  export let onOpenEntity: (entityId: string) => void;
  export let onBack: () => void;

  const TYPE_NAMES: Record<EntityType, string> = { PERSON: 'Person', ORGANIZATION: 'Organization', PLACE: 'Place', EVENT: 'Event' };

  let profile: EntityProfile | null = null;
  let reviewedOnly = false;
  let loadError: string | null = null;
  let notice: string | null = null;
  let error: string | null = null;
  let busy = false;
  let loaded = '';

  $: key = `${collectionId}|${entityId}|${reviewedOnly}`;
  $: if (key !== loaded) {
    loaded = key;
    void load();
  }

  $: mentionLines = profile?.mentions.flatMap((group) => group.lines) ?? [];
  $: disagreements = (() => {
    const groups = new Map<string, { name: string; kind: string; unit?: string | null; values: Map<string, EntityLine[]> }>();
    for (const line of mentionLines) for (const property of line.properties ?? []) {
      if (property.kind === 'TEXT') continue;
      const key = `${property.name}\u0000${property.kind}\u0000${property.unit ?? ''}`;
      let group = groups.get(key);
      if (!group) { group = { name: property.name, kind: property.kind, unit: property.unit, values: new Map() }; groups.set(key, group); }
      const sources = group.values.get(property.value) ?? [];
      sources.push(line);
      group.values.set(property.value, sources);
    }
    return [...groups.values()].filter((group) => group.values.size > 1);
  })();
  $: typeName = TYPE_NAMES[profile?.type ?? ''] ?? (profile?.type ?? '').toLowerCase().split('_').map((part) => part.charAt(0).toUpperCase() + part.slice(1)).join(' ');

  async function load(): Promise<void> {
    loadError = null;
    try {
      profile = await getEntity(collectionId, entityId, reviewedOnly);
    } catch (failure) {
      profile = null;
      loadError = describe(failure);
    }
  }

  async function decide(line: EntityLine, decision: ClaimDecision, fields?: Record<string, string | null>): Promise<void> {
    busy = true;
    notice = null;
    error = null;
    try {
      await reviewClaim(collectionId, line, decision, fields);
      await load();
    } catch (failure) {
      if (failure instanceof ApiError && failure.code === 'EDIT_CONFLICT') {
        notice = 'Someone changed this; showing the current version.';
        await load();
      } else {
        error = describe(failure);
      }
    } finally {
      busy = false;
    }
  }

  function when(line: EntityLine): string {
    if (line.dateFrom) return line.clockFrom ? `${line.dateFrom} ${line.clockFrom.slice(0, 5)}` : line.dateFrom;
    return line.timeText ?? 'date unknown';
  }

  function says(line: EntityLine): string {
    if (line.kind === 'RELATION') return [line.label, line.otherName].filter(Boolean).join(' ');
    return line.otherName ?? line.excerpt;
  }

  function describe(failure: unknown): string {
    if (failure instanceof ApiError) return failure.message;
    return failure instanceof Error ? failure.message : 'Something went wrong.';
  }
</script>

<section class="entity" aria-labelledby="entity-heading">
  <button type="button" class="link" onclick={onBack}>← All people & places</button>
  {#if loadError !== null}
    <p role="alert">{loadError}</p>
  {:else if profile === null}
    <p role="status">Loading…</p>
  {:else}
    <header>
      <h2 id="entity-heading">{profile.displayName} <span class="type">· {typeName}</span></h2>
      <label class="check"><input type="checkbox" bind:checked={reviewedOnly} /> Reviewed only</label>
    </header>
    {#if profile.names.length > 0}<p class="also">Also: {profile.names.join(', ')}</p>{/if}
    {#if disagreements.length > 0}
      <section aria-label="Values to compare">
        <h3>Values to compare</h3>
        <p class="hint">These values differ across mentions. Compare their sources before treating them as a conflict.</p>
        {#each disagreements as disagreement (`${disagreement.name}:${disagreement.kind}:${disagreement.unit ?? ''}`)}
          <h4>{disagreement.name} ({disagreement.kind}{disagreement.unit ? `, ${disagreement.unit}` : ''})</h4>
          {#each [...disagreement.values.entries()] as [value, sources] (value)}
            <p><strong>{value}</strong></p>
            <ul>{#each sources as source (`${source.claimId}:${source.documentId}`)}
              <li><EntityLineView line={source} {canEdit} {busy} text={`${source.documentTitle}: “${source.excerpt}”`} onOpen={onOpenLine} onDecide={decide} /></li>
            {/each}</ul>
          {/each}
        {/each}
      </section>
    {/if}
    <p class="counts">
      {profile.mentionCount} {profile.mentionCount === 1 ? 'mention' : 'mentions'} in {profile.documentCount}
      {profile.documentCount === 1 ? 'document' : 'documents'}{profile.toReview > 0 ? ` · ${profile.toReview} to review` : ''}
    </p>
    {#if notice !== null}<p role="status" class="notice">{notice}</p>{/if}
    {#if error !== null}<p role="alert">{error}</p>{/if}

    <h3 id="timeline-heading">Timeline</h3>
    {#if profile.timeline.length === 0}
      <p class="hint">No dated events or relations.</p>
    {:else}
      <ul aria-labelledby="timeline-heading">
        {#each profile.timeline as line (line.claimId)}
          <li><span class="when">{when(line)}</span><EntityLineView {line} {canEdit} {busy} text={says(line)} onOpen={onOpenLine} onDecide={decide} /></li>
        {/each}
      </ul>
    {/if}

    <h3>Connections</h3>
    {#if profile.connections.length === 0 && profile.coOccurring.length === 0}
      <p class="hint">No connections yet.</p>
    {:else}
      <ul aria-label="Connections">
        {#each profile.connections as connection (connection.entityId)}
          <li>
            <button type="button" class="link" onclick={() => onOpenEntity(connection.entityId)}>{connection.name}</button>
            <span>{connection.labels.join(', ')}</span>
            <span class="hint">{connection.sources} {connection.sources === 1 ? 'source' : 'sources'}</span>
          </li>
        {/each}
      </ul>
      {#if profile.coOccurring.length > 0}
        <p class="hint">Often in the same passage:</p>
        <ul aria-label="Often in the same passage">
          {#each profile.coOccurring as other (other.entityId)}
            <li><button type="button" class="link" onclick={() => onOpenEntity(other.entityId)}>{other.name}</button> <span class="hint">{other.units}</span></li>
          {/each}
        </ul>
      {/if}
    {/if}

    <h3>Mentions</h3>
    {#each profile.mentions as group (group.documentId)}
      <h4>{group.documentTitle} ({group.lines.length})</h4>
      <ul aria-label={`Mentions in ${group.documentTitle}`}>
        {#each group.lines as line (line.claimId)}
          <li>
            {#if line.properties?.length}
              <dl>{#each line.properties as property (`${property.name}:${property.value}`)}<dt>{property.name}</dt><dd>{property.value}{property.unit ? ` ${property.unit}` : ''}</dd>{/each}</dl>
            {/if}
            <EntityLineView {line} {canEdit} {busy} text={`“${line.excerpt}”`} onOpen={onOpenLine} onDecide={decide} />
          </li>
        {/each}
      </ul>
    {/each}
  {/if}
</section>

<style>
  .entity { display: grid; gap: 0.55rem; }
  header { display: flex; flex-wrap: wrap; align-items: baseline; justify-content: space-between; gap: 0.6rem; }
  h2 { margin: 0; font-size: 1.15rem; }
  h3 { margin: 0.7rem 0 0; font-size: 0.95rem; }
  h4 { margin: 0.4rem 0 0; font-size: 0.85rem; color: #b8bcbb; }
  p { margin: 0; }
  ul { display: grid; gap: 0.35rem; margin: 0; padding: 0; list-style: none; }
  .type, .also, .counts, .hint { color: #929997; font-size: 0.85rem; }
  .when { display: inline-block; min-width: 8.5rem; color: #b8bcbb; font-variant-numeric: tabular-nums; }
  .notice { color: #d8a657; }
  .check { font-size: 0.85rem; }
  button.link { border: 0; background: none; padding: 0; color: #c4a77d; text-decoration: underline; cursor: pointer; font: inherit; justify-self: start; }
</style>
