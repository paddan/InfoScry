<script lang="ts">
  import { onMount, tick } from 'svelte';
  import {
    ApiError,
    getEntityCensus,
    setEntitySettings,
    startEntityExtraction,
    type EntityCensus,
    type EntityOntology,
    type JobApiView,
    type LlmProfile,
  } from './api';
  import { containDialogFocus, holdDialogFocus } from './dialogFocus';
  import { CORE_TYPES, typeLabel } from './ontology';

  export let collectionId: string;
  export let collectionName: string;
  export let profiles: Pick<LlmProfile, 'id' | 'name'>[];
  /** The collection's default extraction profile, pre-filling the choice. */
  export let defaultProfileId: string | null = null;
  /** The collection version the default was read at; when given, an editor can make the choice the default. */
  export let settingsVersion: number | null = null;
  export let onClose: () => void;
  export let onStarted: (job: JobApiView) => void;
  /** The collection's saved type definitions, named in the dialog so editors know what is read. */
  export let ontology: EntityOntology = { version: 0, types: [] };
  /** Opens with Extract again chosen, as after saving new definitions. */
  export let initialAgain = false;

  const SKIP_REASONS: Record<string, string> = { BUSY: 'being read now', FAILED_TWICE: 'failed twice' };

  let profileId = profiles.find((profile) => profile.id === defaultProfileId)?.id ?? profiles[0]?.id ?? '';
  let again = initialAgain;
  let makeDefault = false;
  let census: EntityCensus | null = null;
  let loadError: string | null = null;
  let error: string | null = null;
  let starting = false;
  let dialog: HTMLElement | null = null;
  let select: HTMLSelectElement | null = null;
  let request = 0;

  $: void load(profileId, again);
  $: running = census?.job != null && (census.job.state === 'QUEUED' || census.job.state === 'RUNNING');
  $: profileName = profiles.find((profile) => profile.id === profileId)?.name ?? profileId;
  $: offerDefault = settingsVersion !== null && profileId !== '' && profileId !== defaultProfileId;
  $: typeNames = [
    ...CORE_TYPES.map((type) => type.label.toLowerCase()),
    ...ontology.types.filter((type) => !CORE_TYPES.some((core) => core.name === type.name)).map((type) => typeLabel(type.name).toLowerCase()),
  ];
  $: typesSentence = `Reads ${typeNames.slice(0, -1).join(', ')} and ${typeNames[typeNames.length - 1]}${
    ontology.types.some((type) => type.properties.length > 0) ? ', with the properties defined for them' : ''
  }.`;
  $: canStart = census !== null && !starting && (running || census.toRead > 0);

  onMount(() => {
    void tick().then(() => select?.focus());
  });

  async function load(profile: string, readAgain: boolean): Promise<void> {
    const mine = ++request;
    loadError = null;
    census = null;
    try {
      const counted = await getEntityCensus(collectionId, profile || null, readAgain);
      if (mine === request) census = counted;
    } catch (failure) {
      if (mine === request) loadError = describe(failure);
    }
  }

  function count(n: number): string {
    return `${n.toLocaleString('en-US')} ${n === 1 ? 'unit' : 'units'}`;
  }

  function cost(value: number | null | undefined): string {
    return value == null ? 'unknown' : `$${value.toFixed(2)}`;
  }

  async function start(event: SubmitEvent): Promise<void> {
    event.preventDefault();
    if (!canStart || census === null) return;
    if (running && census.job !== null) {
      onStarted(census.job);
      return;
    }
    starting = true;
    error = null;
    holdDialogFocus(dialog);
    try {
      if (offerDefault && makeDefault && settingsVersion !== null) await setEntitySettings(collectionId, profileId, settingsVersion);
      onStarted(await startEntityExtraction(collectionId, profileId, again, census.toRead));
    } catch (failure) {
      error = describe(failure);
      starting = false;
    }
  }

  function describe(failure: unknown): string {
    if (failure instanceof ApiError) return failure.message;
    return failure instanceof Error ? failure.message : 'Something went wrong.';
  }

  function handleKeydown(event: KeyboardEvent): void {
    if (event.key === 'Escape') {
      event.preventDefault();
      if (!starting) onClose();
    } else if (event.key === 'Tab') {
      containDialogFocus(event, dialog);
    }
  }
</script>

<div class="confirm-backdrop" aria-hidden="true" onclick={() => !starting && onClose()}></div>
<div
  class="confirm-dialog"
  role="dialog"
  aria-modal="true"
  aria-labelledby="entity-extraction-heading"
  bind:this={dialog}
  tabindex="-1"
  onkeydown={handleKeydown}
>
  <form class="confirm-form" onsubmit={start}>
    <h2 id="entity-extraction-heading">Extract people, places and events</h2>
    <p class="hint">
      Each passage of {collectionName} is sent to the chosen LLM profile, which lists what it names, each with the
      excerpt that says so. Passages already read are kept.
    </p>
    <p class="hint">{typesSentence}</p>
    <div class="field">
      <label for="entity-profile">Profile</label>
      <select id="entity-profile" bind:this={select} bind:value={profileId} disabled={starting || profiles.length === 0}>
        {#each profiles as profile (profile.id)}
          <option value={profile.id}>{profile.name}</option>
        {/each}
      </select>
    </div>
    {#if offerDefault}
      <label class="check"><input type="checkbox" bind:checked={makeDefault} disabled={starting} /> Make this the collection default</label>
    {/if}
    <label class="check"><input type="checkbox" bind:checked={again} disabled={starting} /> Extract again</label>
    <p class="hint">Reads every passage again, including those already read, with the current types. This costs as much as the first reading.</p>
    {#if loadError !== null}
      <p role="alert">{loadError}</p>
    {:else if census === null}
      <p role="status">Counting passages…</p>
    {:else}
      <div role="status">
        <p>{count(census.toRead)} will be read.</p>
        <p>{count(census.current)} already have a current extraction.</p>
        {#if !again && (census.earlierDefinitions ?? 0) > 0}
          <p class="notice">
            {count(census.earlierDefinitions ?? 0)} {census.earlierDefinitions === 1 ? 'was' : 'were'} read before the current
            types were saved and keep their earlier values. Choose Extract again to read them with the current types.
          </p>
        {/if}
        {#if Object.keys(census.skipped).length > 0}
          <ul>
            {#each Object.entries(census.skipped) as [reason, n] (reason)}
              <li>{count(n)} left out: {SKIP_REASONS[reason] ?? reason}</li>
            {/each}
          </ul>
        {/if}
        {#if running}
          <p class="hint">Extraction is already running in this collection.</p>
        {:else if census.toRead > 0}
          <p class="approval">Send up to {count(census.toRead)} to {profileName}. Estimated cost: {cost(census.estimatedCostUsd)}.</p>
        {/if}
      </div>
    {/if}
    {#if error !== null}<p role="alert">{error}</p>{/if}
    <div class="actions end">
      <button type="submit" class="primary" disabled={!canStart}>{running ? 'Show run' : starting ? 'Starting…' : 'Start'}</button>
      <button type="button" class="cancel" onclick={onClose} disabled={starting}>Cancel</button>
    </div>
  </form>
</div>

<style>
  .confirm-backdrop { position: fixed; inset: 0; background: rgba(8, 9, 10, 0.62); }
  .confirm-dialog { position: fixed; top: 50%; left: 50%; z-index: 2; transform: translate(-50%, -50%); width: min(36rem, calc(100vw - 2rem)); max-height: calc(100vh - 2rem); overflow: auto; border: 1px solid #3a3e3e; border-radius: 0.6rem; background: #1d2021; padding: 1.15rem; }
  .confirm-form { display: grid; gap: 0.7rem; }
  h2 { margin: 0; font-size: 1.05rem; }
  p { margin: 0; }
  ul { display: grid; gap: 0.3rem; margin: 0.4rem 0 0; padding-left: 1.1rem; font-size: 0.85rem; }
  .field { display: grid; gap: 0.35rem; }
  label { color: #b8bcbb; font-size: 0.82rem; }
  select { border: 1px solid #383d3e; border-radius: 0.48rem; background: #202324; padding: 0.55rem 0.65rem; color: #e8e9e7; font: inherit; }
  .hint { color: #929997; font-size: 0.82rem; }
  .approval { margin-top: 0.4rem; }
  .notice { color: #d8a657; margin-top: 0.3rem; }
  .actions { display: flex; flex-wrap: wrap; align-items: center; gap: 0.55rem; }
  .actions.end { justify-content: end; }
  button.primary { border-color: #c4a77d; background: #c4a77d; color: #1c1b18; font-weight: 650; }
  button.primary:hover:not(:disabled) { background: #d4ba94; }
</style>
