<script lang="ts">
  import type { ClaimDecision, EntityLine } from './api';

  export let line: EntityLine;
  export let canEdit = false;
  export let busy = false;
  /** What the line says, shown before its source. */
  export let text: string;
  export let onOpen: (line: EntityLine) => void;
  export let onDecide: (line: EntityLine, decision: ClaimDecision, fields?: Record<string, string | null>) => void = () => {};

  let correcting = false;
  let correction = '';

  $: reviewed = line.status === 'CONFIRMED' || line.status === 'CORRECTED';
  $: earlier = line.textChanged && typeof line.revisionId === 'string' && line.revisionId.length > 0;
  $: sourceName = `${line.documentTitle}, ${line.locatorLabel}${earlier ? ' (earlier text)' : ''}`;
  $: field = line.kind === 'RELATION' ? 'label' : 'name';

  function startCorrecting(): void {
    correction = (line.kind === 'RELATION' ? line.label : line.otherName) ?? '';
    correcting = true;
  }

  function saveCorrection(event: SubmitEvent): void {
    event.preventDefault();
    const value = correction.trim();
    if (value.length === 0) return;
    correcting = false;
    onDecide(line, 'correct', { [field]: value });
  }
</script>

<span class="mark" role="img" aria-label={reviewed ? 'reviewed' : 'unreviewed'}>{reviewed ? '●' : '○'}</span>
<span class="text">{text}</span>
<button type="button" class="link source" onclick={() => onOpen(line)}>{sourceName}</button>
{#if line.textChanged}<span class="changed">text changed since extraction</span>{/if}
{#if canEdit && line.status !== 'OUTDATED'}
  <span class="decisions">
    {#if line.status !== 'CONFIRMED'}
      <button type="button" disabled={busy} aria-label={`Confirm: ${text}`} onclick={() => onDecide(line, 'confirm')}>Confirm</button>
    {/if}
    <button type="button" disabled={busy} aria-label={`Correct: ${text}`} onclick={startCorrecting}>Correct…</button>
    {#if line.status !== 'REJECTED'}
      <button type="button" disabled={busy} aria-label={`Reject: ${text}`} onclick={() => onDecide(line, 'reject')}>Reject</button>
    {/if}
  </span>
  {#if correcting}
    <form class="correct" onsubmit={saveCorrection}>
      <label>{field === 'label' ? 'Relation' : 'Name'} <input bind:value={correction} maxlength={field === 'label' ? 60 : 200} /></label>
      <button type="submit" disabled={busy}>Save</button>
      <button type="button" onclick={() => (correcting = false)}>Cancel</button>
    </form>
  {/if}
{/if}

<style>
  .mark { display: inline-block; width: 1.1rem; color: #c4a77d; }
  .text { margin-right: 0.5rem; }
  .source { font-size: 0.85rem; }
  .changed { margin-left: 0.4rem; color: #d8a657; font-size: 0.78rem; }
  .decisions { display: inline-flex; gap: 0.3rem; margin-left: 0.5rem; }
  .decisions button, .correct button { padding: 0.1rem 0.45rem; font-size: 0.78rem; }
  .correct { display: flex; flex-wrap: wrap; align-items: center; gap: 0.4rem; margin: 0.35rem 0 0 1.1rem; font-size: 0.82rem; }
  button.link { border: 0; background: none; padding: 0; color: #c4a77d; text-decoration: underline; cursor: pointer; font: inherit; }
</style>
