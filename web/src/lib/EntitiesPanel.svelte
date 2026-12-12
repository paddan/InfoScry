<script lang="ts">
  import {
    ApiError,
    getEntityReview,
    getEntityOntology,
    getEntitySettings,
    listEntities,
    listLlmProfiles,
    type EntityLine,
    type EntityListRow,
    type EntityType,
    type EntityOntology,
    type JobApiView,
    type LlmProfile,
  } from './api';
  import EntityExtractionDialog from './EntityExtractionDialog.svelte';
  import EntityProfile from './EntityProfile.svelte';
  import EntityReview from './EntityReview.svelte';
  import OntologyEditor from './OntologyEditor.svelte';
  import { typeLabel } from './ontology';

  export let collectionId: string;
  export let collectionName: string;
  export let canEdit = false;
  export let onOpenLine: (line: EntityLine) => void;

  const PAGE = 50;
  const TYPES: { value: EntityType | ''; label: string }[] = [
    { value: '', label: 'All' },
    { value: 'PERSON', label: 'People' },
    { value: 'ORGANIZATION', label: 'Organizations' },
    { value: 'PLACE', label: 'Places' },
    { value: 'EVENT', label: 'Events' },
  ];

  let view: 'list' | 'entity' | 'review' = 'list';
  let entityId = '';
  let name = '';
  let type: EntityType | '' = '';
  let reviewedOnly = false;
  let rows: EntityListRow[] = [];
  let total = 0;
  let offset = 0;
  let loading = false;
  let error: string | null = null;
  let proposals = 0;
  let outdated = 0;
  let dialogProfiles: Pick<LlmProfile, 'id' | 'name'>[] | null = null;
  let dialogDefault: string | null = null;
  let notice: string | null = null;
  let request = 0;
  let ontology: EntityOntology = { version: 0, types: [] };
  let ontologyLoad = 0;
  let ontologyCollection = '';
  let ontologyReady = false;
  let dialogAgain = false;

  $: if (collectionId !== ontologyCollection) {
    ontologyCollection = collectionId;
    ontologyReady = false;
    ontology = { version: 0, types: [] };
    type = '';
    void loadOntology(collectionId);
  }

  async function loadOntology(collection: string): Promise<void> {
    if (!collection) return;
    const mine = ++ontologyLoad;
    try {
      const current = await getEntityOntology(collection);
      if (mine !== ontologyLoad || collection !== collectionId) return;
      ontology = current;
      ontologyReady = true;
    } catch (failure) { if (mine === ontologyLoad) error = describe(failure); }
  }

  $: typeOptions = [
    ...TYPES,
    ...ontology.types
      .filter((item) => !TYPES.some((core) => core.value === item.name))
      .map((item) => ({ value: item.name, label: typeLabel(item.name) })),
  ];

  $: void reload(collectionId, type, reviewedOnly);
  $: if (collectionId) view = 'list';

  async function reload(collection: string, kind: EntityType | '', reviewed: boolean, from = 0): Promise<void> {
    if (!collection) return;
    const mine = ++request;
    loading = true;
    error = null;
    try {
      const [page, queue] = await Promise.all([
        listEntities(collection, { type: kind || null, name, reviewedOnly: reviewed, offset: from, limit: PAGE }),
        from === 0 ? getEntityReview(collection) : Promise.resolve(null),
      ]);
      if (mine !== request) return;
      rows = from === 0 ? page.rows : [...rows, ...page.rows];
      total = page.total;
      offset = from;
      if (queue !== null) {
        proposals = queue.names.reduce((sum, group) => sum + group.proposals.length, 0);
        outdated = queue.outdated.length;
      }
    } catch (failure) {
      if (mine === request) error = describe(failure);
    } finally {
      if (mine === request) loading = false;
    }
  }

  function search(event: SubmitEvent): void {
    event.preventDefault();
    void reload(collectionId, type, reviewedOnly);
  }

  function openEntity(id: string): void {
    entityId = id;
    view = 'entity';
  }

  function backToList(): void {
    view = 'list';
    void reload(collectionId, type, reviewedOnly);
  }

  async function openDialog(again = false): Promise<void> {
    notice = null;
    dialogAgain = again;
    try {
      const [profiles, settings] = await Promise.all([listLlmProfiles(), getEntitySettings(collectionId)]);
      dialogDefault = settings.defaultProfileId;
      dialogProfiles = profiles.profiles.filter((profile) => profile.enabled);
    } catch (failure) {
      error = describe(failure);
    }
  }

  function started(job: JobApiView): void {
    dialogProfiles = null;
    notice = job.state === 'RUNNING' ? 'Extraction is running; follow it under Admin → Jobs.' : 'Extraction started; follow it under Admin → Jobs.';
  }

  function counts(row: EntityListRow): string {
    const parts = [
      `${row.mentions} ${row.mentions === 1 ? 'mention' : 'mentions'}`,
      `${row.documents} ${row.documents === 1 ? 'document' : 'documents'}`,
    ];
    if (row.toReview > 0) parts.push(`${row.toReview} to review`);
    return parts.join(' · ');
  }

  function describe(failure: unknown): string {
    if (failure instanceof ApiError) return failure.message;
    return failure instanceof Error ? failure.message : 'Something went wrong.';
  }
</script>

<section class="entities" aria-labelledby="entities-heading">
  <header>
    <h2 id="entities-heading">People & places — {collectionName}</h2>
    {#if canEdit}
      <button type="button" onclick={() => openDialog()}>Extract people, places and events…</button>
    {/if}
  </header>
  {#if notice !== null}<p role="status" class="notice">{notice}</p>{/if}
  {#if view === 'list'}
    {#key collectionId}
      <OntologyEditor
        {collectionId}
        {ontology}
        ready={ontologyReady}
        {canEdit}
        onSaved={(saved) => (ontology = saved)}
        onReload={() => loadOntology(collectionId)}
        onExtractAgain={() => openDialog(true)}
      />
    {/key}
  {/if}

  {#if view === 'entity'}
    <EntityProfile {collectionId} {entityId} {canEdit} {onOpenLine} onOpenEntity={openEntity} onBack={backToList} />
  {:else if view === 'review'}
    <button type="button" class="link" onclick={backToList}>← All people & places</button>
    <EntityReview {collectionId} {canEdit} {onOpenLine} />
  {:else}
    <form class="filters" onsubmit={search}>
      <label>Search names <input type="search" bind:value={name} /></label>
      <label>Type
        <select bind:value={type}>
          {#each typeOptions as option (option.value)}<option value={option.value}>{option.label}</option>{/each}
        </select>
      </label>
      <label class="check"><input type="checkbox" bind:checked={reviewedOnly} /> Reviewed only</label>
      <button type="submit">Search</button>
    </form>
    {#if error !== null}<p role="alert">{error}</p>{/if}
    <p class="hint" role="status">{loading ? 'Loading…' : `${total.toLocaleString('en-US')} found`}</p>
    {#if !loading && rows.length === 0 && error === null}
      <p class="hint">Nothing extracted yet{canEdit ? ': use Extract people, places and events… to start.' : '.'}</p>
    {/if}
    <ul class="rows">
      {#each rows as row (row.id)}
        <li>
          <button type="button" class="link" onclick={() => openEntity(row.id)}>{row.displayName}</button>
          <span class="hint">{counts(row)}</span>
        </li>
      {/each}
    </ul>
    {#if rows.length < total}
      <button type="button" disabled={loading} onclick={() => reload(collectionId, type, reviewedOnly, offset + PAGE)}>Show more</button>
    {/if}
    {#if proposals > 0 || outdated > 0}
      <p class="review-line">
        To review: {proposals} same-name {proposals === 1 ? 'proposal' : 'proposals'} · {outdated}
        {outdated === 1 ? 'claim' : 'claims'} whose source text changed
        <button type="button" onclick={() => (view = 'review')}>Review</button>
      </p>
    {/if}
  {/if}
</section>

{#if dialogProfiles !== null}
  <EntityExtractionDialog
    {collectionId}
    {collectionName}
    profiles={dialogProfiles}
    defaultProfileId={dialogDefault}
    {ontology}
    initialAgain={dialogAgain}
    onClose={() => (dialogProfiles = null)}
    onStarted={started}
  />
{/if}

<style>
  .entities { display: grid; gap: 0.6rem; }
  header { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 0.6rem; }
  h2 { margin: 0; font-size: 1.1rem; }
  p { margin: 0; }
  .filters { display: flex; flex-wrap: wrap; align-items: end; gap: 0.7rem; }
  .filters label { display: grid; gap: 0.25rem; color: #b8bcbb; font-size: 0.82rem; }
  .filters label.check { display: flex; align-items: center; gap: 0.35rem; }
  .rows { display: grid; gap: 0.35rem; margin: 0; padding: 0; list-style: none; }
  .rows li { display: flex; flex-wrap: wrap; justify-content: space-between; gap: 0.6rem; border-bottom: 1px solid #2c3030; padding: 0.3rem 0; }
  .hint { color: #929997; font-size: 0.85rem; }
  .notice { color: #d8a657; }
  .review-line { display: flex; flex-wrap: wrap; align-items: center; gap: 0.5rem; font-size: 0.9rem; }
  button.link { border: 0; background: none; padding: 0; color: #c4a77d; text-decoration: underline; cursor: pointer; font: inherit; justify-self: start; }
</style>
