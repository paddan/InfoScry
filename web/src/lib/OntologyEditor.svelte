<script lang="ts">
  import { tick } from 'svelte';
  import { ApiError, putEntityOntology, type EntityOntology, type OntologyProperty } from './api';
  import {
    CORE_TYPES,
    KIND_HINTS,
    KIND_LABELS,
    draftErrors,
    draftOf,
    humanize,
    propertyNameOf,
    typeLabel,
    typeNameOf,
    typesFromDraft,
    type DraftProperty,
    type OntologyDraft,
    type PropertyKind,
  } from './ontology';

  /** The collection's saved definitions; the panel reloads them for each collection. */
  export let collectionId: string;
  export let ontology: EntityOntology;
  export let ready = false;
  export let canEdit = false;
  export let onSaved: (saved: EntityOntology) => void;
  /** Reads the current definitions again after someone else saved first. */
  export let onReload: () => Promise<void>;
  export let onExtractAgain: () => void;

  const KINDS: PropertyKind[] = ['TEXT', 'NUMBER', 'DATE', 'CHOICE'];

  let editing = false;
  let draft: OntologyDraft = draftOf([]);
  let snapshot = '';
  let checked = false;
  let saving = false;
  let serverError: string | null = null;
  let conflict = false;
  let confirmDiscard = false;
  let savedNotice = false;
  let form: HTMLFormElement | undefined;

  $: errors = draftErrors(draft);
  $: shown = checked ? errors : new Map<string, string>();
  $: dirty = editing && JSON.stringify(draft) !== snapshot;
  $: extended = ontology.types.filter((type) => CORE_TYPES.some((core) => core.name === type.name) && type.properties.length > 0);
  $: custom = ontology.types.filter((type) => !CORE_TYPES.some((core) => core.name === type.name));
  $: summary = [...CORE_TYPES.map((type) => type.label), ...custom.map((type) => typeLabel(type.name))].join(', ');

  function describeProperty(property: OntologyProperty): string {
    const kind = property.kind === 'NUMBER' ? `number, ${property.unit}`
      : property.kind === 'CHOICE' ? `one of: ${(property.options ?? []).join(', ')}`
      : KIND_LABELS[property.kind].toLowerCase();
    return `${humanize(property.name)} (${kind})`;
  }

  function begin(): void {
    draft = draftOf(ontology.types);
    snapshot = JSON.stringify(draft);
    checked = false;
    serverError = null;
    conflict = false;
    confirmDiscard = false;
    savedNotice = false;
    editing = true;
  }

  function newProperty(): DraftProperty {
    return { label: '', original: null, kind: 'TEXT', unit: '', options: [] };
  }

  function addCoreProperty(index: number): void {
    draft.core[index].properties = [...draft.core[index].properties, newProperty()];
  }

  function addType(): void {
    draft.custom = [...draft.custom, { label: '', original: null, description: '', properties: [] }];
  }

  function addCustomProperty(index: number): void {
    draft.custom[index].properties = [...draft.custom[index].properties, newProperty()];
  }

  function removeType(index: number): void {
    draft.custom = draft.custom.filter((_, i) => i !== index);
  }

  function removeProperty(group: 'core' | 'custom', index: number, propertyIndex: number): void {
    draft[group][index].properties = draft[group][index].properties.filter((_, i) => i !== propertyIndex);
  }

  function changeKind(property: DraftProperty, kind: PropertyKind): void {
    property.kind = kind;
    property.unit = '';
    property.options = kind === 'CHOICE' ? [''] : [];
    draft = draft;
  }

  function addOption(property: DraftProperty): void {
    property.options = [...property.options, ''];
    draft = draft;
  }

  function removeOption(property: DraftProperty, index: number): void {
    property.options = property.options.filter((_, i) => i !== index);
    draft = draft;
  }

  function setOption(property: DraftProperty, index: number, value: string): void {
    property.options[index] = value;
    draft = draft;
  }

  async function save(event: SubmitEvent): Promise<void> {
    event.preventDefault();
    checked = true;
    serverError = null;
    if (errors.size > 0) {
      await tick();
      form?.querySelector<HTMLElement>('[aria-invalid="true"]')?.focus();
      return;
    }
    saving = true;
    try {
      const saved = await putEntityOntology(collectionId, { version: ontology.version, types: typesFromDraft(draft) });
      onSaved(saved);
      editing = false;
      conflict = false;
      savedNotice = true;
    } catch (failure) {
      if (failure instanceof ApiError && failure.code === 'EDIT_CONFLICT') {
        conflict = true;
        await onReload();
      } else {
        serverError = failure instanceof Error ? failure.message : 'Could not save the types.';
      }
    } finally {
      saving = false;
    }
  }

  function cancel(): void {
    if (dirty && !confirmDiscard) {
      confirmDiscard = true;
      return;
    }
    editing = false;
    confirmDiscard = false;
  }
</script>

{#snippet propertyEditor(group: 'core' | 'custom', typeIndex: number, property: DraftProperty, index: number)}
  {@const at = `${group}.${typeIndex}.properties.${index}`}
  <fieldset class="property">
    <legend>{property.label.trim() || `Property ${index + 1}`}</legend>
    <div class="row">
      <label>Property name
        <input
          value={property.label}
          oninput={(event) => { property.label = event.currentTarget.value; draft = draft; }}
          placeholder="Weight"
          aria-invalid={shown.has(`${at}.label`)}
          aria-describedby={shown.has(`${at}.label`) ? `${at}.label-error` : undefined}
        />
      </label>
      <label>Property kind
        <select value={property.kind} onchange={(event) => changeKind(property, event.currentTarget.value as PropertyKind)}>
          {#each KINDS as kind (kind)}<option value={kind}>{KIND_LABELS[kind]}</option>{/each}
        </select>
      </label>
      {#if property.kind === 'NUMBER'}
        <label>Unit
          <input
            class="short"
            value={property.unit}
            oninput={(event) => { property.unit = event.currentTarget.value; draft = draft; }}
            placeholder="kg"
            aria-invalid={shown.has(`${at}.unit`)}
            aria-describedby={shown.has(`${at}.unit`) ? `${at}.unit-error` : undefined}
          />
        </label>
      {/if}
    </div>
    {#if shown.has(`${at}.label`)}<p class="error" id={`${at}.label-error`}>{shown.get(`${at}.label`)}</p>{/if}
    {#if shown.has(`${at}.unit`)}<p class="error" id={`${at}.unit-error`}>{shown.get(`${at}.unit`)}</p>{/if}
    {#if property.kind === 'CHOICE'}
      <fieldset class="options" aria-describedby={shown.has(`${at}.options`) ? `${at}.options-error` : undefined}>
        <legend>Options</legend>
        {#each property.options as option, optionIndex (optionIndex)}
          <div class="row">
            <label>Option {optionIndex + 1}
              <input value={option} aria-invalid={shown.has(`${at}.options`) && option.trim() === ''} oninput={(event) => setOption(property, optionIndex, event.currentTarget.value)} />
            </label>
            <button type="button" class="link" onclick={() => removeOption(property, optionIndex)}>Remove option {optionIndex + 1}</button>
          </div>
        {/each}
        <button type="button" onclick={() => addOption(property)}>Add option</button>
        {#if shown.has(`${at}.options`)}<p class="error" id={`${at}.options-error`}>{shown.get(`${at}.options`)}</p>{/if}
      </fieldset>
    {/if}
    <p class="hint">{KIND_HINTS[property.kind]}{#if property.label.trim() !== '' && propertyNameOf(property) !== property.label.trim()}{' '}Saved as {propertyNameOf(property)}.{/if}</p>
    <button type="button" class="link" onclick={() => removeProperty(group, typeIndex, index)}>Remove property {property.label.trim() || index + 1}</button>
  </fieldset>
{/snippet}

<section class="ontology" aria-labelledby="ontology-heading">
  {#if !editing}
    <details>
      <summary><span id="ontology-heading">What is extracted</span>{#if ready}<span class="hint">: {summary}</span>{/if}</summary>
      <div class="body">
        <p class="hint">
          Every passage is read for people, organizations, places and events.
          {#if custom.length > 0 || extended.length > 0}This collection also captures the following.{:else if canEdit}You can add types of your own, such as Vehicle, or details to capture for a built-in type, such as a person's date of birth.{/if}
        </p>
        {#if !ready}
          <p role="status">Loading types…</p>
        {:else if custom.length > 0 || extended.length > 0}
          <ul class="overview">
            {#each extended as type (type.name)}
              <li><strong>{typeLabel(type.name)}</strong> <span class="hint">(built in)</span>: {type.properties.map(describeProperty).join('; ')}</li>
            {/each}
            {#each custom as type (type.name)}
              <li>
                <strong>{typeLabel(type.name)}</strong>: <span>{type.description}</span>
                {#if type.properties.length > 0}<br /><span class="hint">Properties: {type.properties.map(describeProperty).join('; ')}</span>{/if}
              </li>
            {/each}
          </ul>
        {/if}
        {#if canEdit}<button type="button" disabled={!ready} onclick={begin}>Edit types and properties</button>{/if}
      </div>
    </details>
    {#if savedNotice}
      <div class="saved" role="status">
        <p>Types saved. Passages read from now on use them. Passages already read keep their earlier values until you extract again.</p>
        <button type="button" onclick={onExtractAgain}>Extract again…</button>
      </div>
    {/if}
  {:else}
    <form bind:this={form} onsubmit={save} novalidate>
      <h3 id="ontology-heading">Types and properties</h3>
      <p class="hint">
        The model reads each passage for these types and copies the values it finds. A value is kept only when the
        passage states it, so every value links to its source.
      </p>

      <fieldset class="group">
        <legend>Built-in types</legend>
        <p class="hint">Add a property to capture a detail for every mention of a built-in type.</p>
        {#each draft.core as type, typeIndex (type.name)}
          <fieldset class="type">
            <legend>{typeLabel(type.name)}</legend>
            {#each type.properties as property, index (index)}
              {@render propertyEditor('core', typeIndex, property, index)}
            {/each}
            <button type="button" onclick={() => addCoreProperty(typeIndex)}>Add property to {typeLabel(type.name)}</button>
          </fieldset>
        {/each}
      </fieldset>

      <fieldset class="group">
        <legend>Your types</legend>
        {#if draft.custom.length === 0}
          <p class="hint">For example, a Vehicle type with a weight in kg and a registration number.</p>
        {/if}
        {#each draft.custom as type, typeIndex (typeIndex)}
          {@const at = `custom.${typeIndex}`}
          <fieldset class="type">
            <legend>{type.label.trim() || 'New type'}</legend>
            <label>Type name
              <input
                bind:value={type.label}
                oninput={() => (draft = draft)}
                placeholder="Vehicle"
                aria-invalid={shown.has(`${at}.label`)}
                aria-describedby={shown.has(`${at}.label`) ? `${at}.label-error` : undefined}
              />
            </label>
            {#if shown.has(`${at}.label`)}<p class="error" id={`${at}.label-error`}>{shown.get(`${at}.label`)}</p>{/if}
            <label>What counts as {type.label.trim() ? `a ${type.label.trim().toLowerCase()}` : 'this type'}? The model reads this.
              <textarea
                rows="2"
                bind:value={type.description}
                oninput={() => (draft = draft)}
                placeholder="Cars, trucks and boats named in police reports, identified by make or registration number."
                aria-invalid={shown.has(`${at}.description`)}
                aria-describedby={shown.has(`${at}.description`) ? `${at}.description-error` : undefined}
              ></textarea>
            </label>
            {#if shown.has(`${at}.description`)}<p class="error" id={`${at}.description-error`}>{shown.get(`${at}.description`)}</p>{/if}
            {#if type.label.trim() !== '' && typeNameOf(type) !== type.label.trim()}<p class="hint">Saved as {typeNameOf(type)}.</p>{/if}
            {#each type.properties as property, index (index)}
              {@render propertyEditor('custom', typeIndex, property, index)}
            {/each}
            <div class="row">
              <button type="button" onclick={() => addCustomProperty(typeIndex)}>Add property to {type.label.trim() || 'this type'}</button>
              <button type="button" class="link" onclick={() => removeType(typeIndex)}>Remove type {type.label.trim() || typeIndex + 1}</button>
            </div>
          </fieldset>
        {/each}
        <button type="button" onclick={addType}>Add type</button>
      </fieldset>

      {#if checked && errors.size > 0}<p role="alert">Fix the marked fields before saving.</p>{/if}
      {#if serverError !== null}<p role="alert">{serverError}</p>{/if}
      {#if conflict}
        <p role="alert">Someone saved other types meanwhile. Your changes are still here; saving them replaces theirs.</p>
        <details>
          <summary>Their saved types</summary>
          <ul class="overview">{#each ontology.types as type (type.name)}
            <li><strong>{typeLabel(type.name)}</strong>: <span>{type.description}</span>{#if type.properties.length > 0}{' '}· {type.properties.map(describeProperty).join('; ')}{/if}</li>
          {/each}</ul>
        </details>
      {/if}
      <div class="row actions">
        <button type="submit" class="primary" disabled={saving}>{saving ? 'Saving…' : 'Save types'}</button>
        {#if confirmDiscard}
          <span role="alert">Discard your changes?</span>
          <button type="button" onclick={cancel}>Discard</button>
          <button type="button" onclick={() => (confirmDiscard = false)}>Keep editing</button>
        {:else}
          <button type="button" onclick={cancel} disabled={saving}>Cancel</button>
        {/if}
      </div>
    </form>
  {/if}
</section>

<style>
  .ontology { display: grid; gap: 0.6rem; border: 1px solid #2c3030; border-radius: 0.5rem; padding: 0.6rem 0.8rem; }
  summary { cursor: pointer; }
  .body, form, fieldset { display: grid; gap: 0.55rem; }
  .body { padding-top: 0.5rem; }
  fieldset { margin: 0; border: 1px solid #2c3030; border-radius: 0.45rem; padding: 0.6rem 0.75rem; }
  fieldset.group { border: 0; padding: 0; }
  legend { color: #d6d0c4; font-weight: 600; padding: 0 0.25rem; }
  fieldset.group > legend { font-size: 0.75rem; letter-spacing: 0.1em; text-transform: uppercase; color: #929997; }
  label { display: grid; gap: 0.25rem; color: #b8bcbb; font-size: 0.82rem; }
  input, select, textarea { font: inherit; }
  input.short { width: 6rem; }
  textarea { resize: vertical; }
  .row { display: flex; flex-wrap: wrap; align-items: end; gap: 0.6rem; }
  .overview { margin: 0; padding-left: 1.1rem; display: grid; gap: 0.3rem; }
  p { margin: 0; }
  .hint { color: #929997; font-size: 0.85rem; }
  .error { color: #e58a7a; font-size: 0.82rem; }
  [aria-invalid='true'] { border-color: #e58a7a; }
  .saved { display: flex; flex-wrap: wrap; align-items: center; gap: 0.6rem; color: #d8a657; }
  button.link { border: 0; background: none; padding: 0; color: #c4a77d; text-decoration: underline; cursor: pointer; font: inherit; justify-self: start; }
  button.primary { border-color: #c4a77d; background: #c4a77d; color: #1c1b18; font-weight: 650; }
</style>
