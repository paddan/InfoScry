<script lang="ts">
  import { isUncheckedImageProfile, methodOptionLabel } from './ocrRescan';
  import { CORE_TYPES, typeLabel } from './ontology';
  import { onDestroy, onMount, tick } from 'svelte';
  import { ApiError, getEntityOntology, getEntitySettings, listLlmProfiles, listReadingMethods, previewImport, previewRescan, startImport, startRescan, type EntityChoice, type ImageExtraction, type ImportPreview, type ImportStarted, type ReadingMethodOption, type RescanPreview, type RescanSelection, type RescanStarted, type ServerFolderRef } from './api';

  export let collectionId: string;
  export let request:
    | { kind: 'import'; uploads: string[]; include: string[]; exclude: string[]; serverFolder?: ServerFolderRef; recursive?: boolean }
    | { kind: 'rescan'; documentId: string; selection?: RescanSelection };
  export let onstarted: (run: ImportStarted | RescanStarted) => void;
  export let oncancel: () => void;
  /** The collection's default for *Extract images*; it only pre-fills the choice. */
  export let defaultImageExtraction: ImageExtraction = 'off';

  type Preview = ImportPreview | RescanPreview;

  /** A server folder import's folder and subfolder choice; nothing for uploads, so their requests stay as they were. */
  function folderOf(current: { serverFolder?: ServerFolderRef; recursive?: boolean }): { serverFolder?: ServerFolderRef; recursive?: boolean } {
    return current.serverFolder ? { serverFolder: { ...current.serverFolder }, recursive: current.recursive ?? false } : {};
  }
  type PendingStart =
    | { kind: 'import'; body: Parameters<typeof startImport>[0] }
    | { kind: 'rescan'; collectionId: string; documentId: string; body: Parameters<typeof startRescan>[2] };
  const requestId = typeof crypto !== 'undefined' && 'randomUUID' in crypto
    ? crypto.randomUUID()
    : `${Date.now()}-${Math.random().toString(36).slice(2)}`;
  const imageOptions: { value: ImageExtraction; label: string }[] = [
    { value: 'off', label: 'Off' },
    { value: 'embedded', label: 'Embedded images' },
    { value: 'all', label: 'Embedded + regions from scanned pages' },
  ];
  let imageExtraction: ImageExtraction = defaultImageExtraction;
  let methods: ReadingMethodOption[] = [];
  let selectedMethod = '';
  let preview: Preview | null = null;
  let loadingMethods = true;
  let previewing = false;
  let submitting = false;
  let error: string | null = null;
  let dialogHeading: HTMLHeadingElement;
  let dialogElement: HTMLDivElement;
  let previousFocus: HTMLElement | null = null;
  let generation = 0;
  let submitLock = false;
  let started = false;
  let pendingStart: PendingStart | null = null;
  /** Profiles people, places and events can be extracted with; empty hides the choice. */
  let entityProfiles: { id: string; name: string }[] = [];
  /** The chosen profile, or '' for None; the collection default pre-fills it. */
  let entityProfileId = '';
  /** The collection's own types, named beside the choice; null until read or when they cannot be read. */
  let collectionTypes: string[] | null = null;
  $: entityTypeNames = collectionTypes === null ? [] : [...CORE_TYPES.map((type) => type.label.toLowerCase()), ...collectionTypes];

  // One unit per page to read, and at least one per file: the same count the reading approval states.
  $: entityUnits = Math.max(pageCount ?? 0, preview !== null && 'files' in preview ? preview.files.length : 1, 1);
  $: entityProfileName = entityProfiles.find((profile) => profile.id === entityProfileId)?.name ?? null;
  $: entityChoice = entityProfileName === null ? null : ({ profileId: entityProfileId, approvedUnits: entityUnits } satisfies EntityChoice);

  async function loadEntityProfiles(): Promise<void> {
    try {
      const [profiles, settings] = await Promise.all([listLlmProfiles(), getEntitySettings(collectionId)]);
      entityProfiles = profiles.profiles.filter((profile) => profile.enabled).map(({ id, name }) => ({ id, name }));
      entityProfileId = entityProfiles.some((profile) => profile.id === settings.defaultProfileId) ? settings.defaultProfileId ?? '' : '';
      void getEntityOntology(collectionId)
        .then((ontology) => {
          collectionTypes = ontology.types
            .filter((type) => !CORE_TYPES.some((core) => core.name === type.name))
            .map((type) => typeLabel(type.name).toLowerCase());
        })
        .catch(() => { collectionTypes = null; });
    } catch {
      // Without the profiles the choice is simply not offered; reading starts as before.
      entityProfiles = [];
    }
  }

  $: pageCount = preview === null ? null : 'totalPages' in preview ? preview.totalPages : preview.pageTotal ?? preview.externalPageUpperBound ?? null;
  $: shownAtLeast = preview !== null && 'atLeast' in preview && preview.atLeast;
  $: documentPageCount = preview !== null && !('files' in preview) && typeof preview.documentPages === 'number' ? preview.documentPages : null;
  // No OCR reads no page by design, so a zero total is what it is for rather than nothing to do.
  $: usesOwnText = selectedMethod === 'none';
  // Keep current text reads nothing and only makes sense to add images to what is already read.
  $: keepsText = selectedMethod === 'keep';
  $: keepNeedsImages = keepsText && imageExtraction === 'off';
  // A rescan that keeps every page's text reads none; it may report no total, or a total of zero.
  $: nothingToRead = !usesOwnText && !keepsText && preview !== null && !('files' in preview) && (pageCount === 0 || ((preview.pageTotal ?? 0) === 0 && documentPageCount !== null && documentPageCount > 0));
  $: importHasNoPagesToRead = preview !== null && 'files' in preview && pageCount === 0;
  $: explicitPages = preview !== null && !('files' in preview) && preview.selection?.mode === 'explicit'
    ? preview.selection.ordinals.map((ordinal) => ordinal + 1)
    : request.kind === 'rescan' && request.selection?.mode === 'explicit'
      ? request.selection.ordinals.map((ordinal) => ordinal + 1)
      : null;
  $: selectedOption = methods.find((entry) => entry.method === selectedMethod);
  $: sendsExternally = selectedOption?.external ?? (preview !== null && 'external' in preview && Boolean(preview.external));
  $: destinationLabel = preview !== null && 'destination' in preview && preview.destination
    ? preview.destination
    : selectedOption?.destination ?? 'this machine';
  $: unknownExternalTotal = preview !== null && 'files' in preview && preview.external && preview.atLeast;
  $: displayedCost = unknownExternalTotal ? null : costTextFor(preview);
  $: confirmationLabel = keepsText
    ? 'Extract images and keep the current text'
    : usesOwnText
    ? request.kind === 'import' ? "Import with the document's own text" : "Use the document's own text"
    : nothingToRead
    ? 'No pages to read'
    : importHasNoPagesToRead
      ? 'Import without image reading'
      : buildConfirmLabel(pageCount, shownAtLeast, sendsExternally, destinationLabel, selectedOption, explicitPages);

  function costTextFor(current: Preview | null): string | null {
    if (current === null) return null;
    if ('estimatedCostUsd' in current && current.estimatedCostUsd !== undefined && current.estimatedCostUsd !== null) return `$${current.estimatedCostUsd.toFixed(4)}${current.costBasis ? ` (${current.costBasis})` : ''}`;
    if ('costBasis' in current && current.costBasis) return current.costBasis;
    if ('costEstimate' in current && current.costEstimate) return `$${current.costEstimate.amountUsd.toFixed(4)} (${current.costEstimate.basis})`;
    if ('costUnavailableReason' in current && current.costUnavailableReason) return current.costUnavailableReason;
    return null;
  }
  function methodName(entry: ReadingMethodOption | undefined): string {
    if (!entry) return '';
    return entry.method.startsWith('llm:') ? entry.label.replace(/^LLM:\s*/i, '') : entry.label;
  }
  function buildConfirmLabel(count: number | null, atLeastCount: boolean, isExternal: boolean, target: string, method: ReadingMethodOption | undefined, pages: number[] | null): string {
    if (count === null || !method) return 'Confirm reading';
    const pageScope = pages === null ? null : pages.length === 1 ? `page ${pages[0]}` : `pages ${pages.join(', ')}`;
    const quantity = `${atLeastCount ? 'at least ' : ''}${count} ${count === 1 ? 'page' : 'pages'}`;
    if (isExternal) return `Send ${pageScope ?? quantity} to ${target} with ${methodName(method)}`;
    if (pageScope !== null) return `Read ${pageScope} with ${method.label}`;
    return `Read ${quantity} with ${method.label}`;
  }
  function describe(failure: unknown): string {
    return failure instanceof Error ? failure.message : 'Something went wrong.';
  }

  async function updatePreview(): Promise<void> {
    if (selectedMethod === '' || pendingStart !== null) return;
    const mine = ++generation;
    const currentRequest = request;
    preview = null;
    error = null;
    if (selectedMethod === 'keep' && imageExtraction === 'off') {
      previewing = false;
      return;
    }
    previewing = true;
    try {
      const next = currentRequest.kind === 'import'
        ? await previewImport({ collection: collectionId, uploads: [...currentRequest.uploads], ...folderOf(currentRequest), include: currentRequest.include, exclude: currentRequest.exclude, method: selectedMethod })
        : currentRequest.selection === undefined
          ? await previewRescan(collectionId, currentRequest.documentId, selectedMethod, undefined, imageExtraction)
          : await previewRescan(collectionId, currentRequest.documentId, selectedMethod, currentRequest.selection, imageExtraction);
      if (mine === generation) preview = next;
    } catch (failure) {
      if (mine === generation) error = describe(failure);
    } finally {
      if (mine === generation) previewing = false;
    }
  }

  async function load(): Promise<void> {
    loadingMethods = true;
    try {
      const list = await (request.kind === 'rescan' ? listReadingMethods(collectionId, 'rescan') : listReadingMethods(collectionId));
      methods = list.methods.filter((entry) => !isUncheckedImageProfile(entry));
      const preferred = methods.find((entry) => entry.method === list.default && entry.available);
      selectedMethod = preferred?.method ?? methods.find((entry) => entry.available)?.method ?? '';
      if (!selectedMethod && methods.length === 0) error = 'No reading methods are available.';
    } catch (failure) {
      error = describe(failure);
    } finally {
      loadingMethods = false;
    }
    // A summary over many files can take long, so the methods are shown first and stay changeable meanwhile.
    if (selectedMethod) await updatePreview();
  }

  async function chooseMethod(event: Event): Promise<void> {
    const value = (event.currentTarget as HTMLSelectElement).value;
    if (value === selectedMethod || !methods.some((entry) => entry.method === value && entry.available)) return;
    selectedMethod = value;
    await updatePreview();
  }

  async function chooseImages(event: Event): Promise<void> {
    const value = (event.currentTarget as HTMLSelectElement).value as ImageExtraction;
    if (value === imageExtraction) return;
    imageExtraction = value;
    // An import's summary does not depend on images; a rescan's does.
    if (request.kind === 'rescan') await updatePreview();
  }

  async function confirm(): Promise<void> {
    if (submitLock || started || keepNeedsImages) return;
    if (pendingStart === null && (preview === null || nothingToRead || !selectedOption?.available || selectedMethod === '')) return;
    submitLock = true;
    submitting = true;
    error = null;
    try {
      if (pendingStart === null) {
        const currentRequest = request;
        const entities = entityChoice === null ? {} : { entityExtraction: entityChoice };
        pendingStart = currentRequest.kind === 'import'
          ? { kind: 'import', body: { collection: collectionId, uploads: [...currentRequest.uploads], ...folderOf(currentRequest), include: [...currentRequest.include], exclude: [...currentRequest.exclude], method: selectedMethod, previewHash: (preview as ImportPreview).previewHash, requestId, imageExtraction, ...entities } }
          : { kind: 'rescan', collectionId, documentId: currentRequest.documentId, body: { previewId: (preview as RescanPreview).previewId, requestId, ...entities } };
      }
      const run = pendingStart.kind === 'import'
        ? await startImport(pendingStart.body)
        : await startRescan(pendingStart.collectionId, pendingStart.documentId, pendingStart.body);
      pendingStart = null;
      started = true;
      onstarted(run);
    } catch (failure) {
      const staleImport = failure instanceof ApiError && failure.code === 'PREVIEW_STALE';
      const staleRescan = failure instanceof ApiError && failure.code === 'STALE_RESCAN_PREVIEW';
      if (staleImport || staleRescan) {
        pendingStart = null;
        const staleMessage = staleImport ? 'The files changed; review the summary again.' : 'The document changed; review the summary again.';
        error = staleMessage;
        await updatePreview();
        error = staleMessage;
      } else if (failure instanceof ApiError && failure.status !== null && failure.status >= 400 && failure.status < 500) {
        // A definitive client refusal cannot have started this request, so a new preview/action is safe.
        pendingStart = null;
        error = describe(failure);
      } else {
        error = 'The start may have reached the server. Retry this exact start before changing its method or closing the dialog.';
      }
    } finally {
      submitLock = false;
      submitting = false;
    }
  }

  onMount(() => {
    previousFocus = document.activeElement instanceof HTMLElement ? document.activeElement : null;
    void load();
    void loadEntityProfiles();
    void tick().then(() => dialogHeading?.focus());
  });

  onDestroy(() => {
    if (previousFocus?.isConnected) previousFocus.focus();
  });

  function containFocus(event: KeyboardEvent): void {
    if (event.key === 'Escape') {
      event.stopPropagation();
      if (pendingStart === null && !submitting) oncancel();
      return;
    }
    if (event.key !== 'Tab') return;
    const focusable = Array.from(dialogElement.querySelectorAll<HTMLElement>(
      'button:not([disabled]), select:not([disabled]), input:not([disabled]), textarea:not([disabled]), a[href], [tabindex]:not([tabindex="-1"])',
    )).filter((element) => !element.hidden && element.getAttribute('aria-hidden') !== 'true');
    if (focusable.length === 0) {
      event.preventDefault();
      dialogHeading.focus();
      return;
    }
    const first = focusable[0];
    const last = focusable[focusable.length - 1];
    if (event.shiftKey && (document.activeElement === first || document.activeElement === dialogHeading)) {
      event.preventDefault();
      last.focus();
    } else if (!event.shiftKey && document.activeElement === last) {
      event.preventDefault();
      first.focus();
    }
  }
</script>

<section class="backdrop" role="presentation">
  <div class="dialog" role="dialog" aria-modal="true" aria-labelledby="start-reading-title" tabindex="-1" data-testid="start-reading-dialog" bind:this={dialogElement} onkeydown={containFocus}>
    <div class="content">
    <h2 id="start-reading-title" tabindex="-1" bind:this={dialogHeading}>{request.kind === 'import' ? 'Start import' : 'Scan again'}</h2>
    {#if loadingMethods}<p role="status">Loading reading methods…</p>{/if}
    {#if !loadingMethods && methods.length > 0}
      <label for="reading-method">Reading method</label>
      <select id="reading-method" data-testid="reading-method" value={selectedMethod} onchange={chooseMethod} disabled={submitting || pendingStart !== null}>
        {#each methods as method (method.method)}
          <option value={method.method} disabled={!method.available}>{methodOptionLabel(method)}</option>
        {/each}
      </select>
      {#each methods.filter((entry) => !entry.available) as method (method.method)}
        <p class="unavailable">{method.label}: {method.unavailableReason ?? 'Unavailable'}</p>
      {/each}
    {/if}
    {#if !loadingMethods && methods.length > 0}
      <label for="image-extraction">Extract images</label>
      <select id="image-extraction" data-testid="image-extraction" value={imageExtraction} onchange={chooseImages} disabled={submitting || pendingStart !== null}>
        {#each imageOptions as option (option.value)}<option value={option.value}>{option.label}</option>{/each}
      </select>
      {#if keepNeedsImages}<p class="unavailable" role="alert">Choose which images to extract.</p>{/if}
    {/if}
    {#if !loadingMethods && entityProfiles.length > 0}
      <label for="entity-extraction">Extract people, places and events with</label>
      <select id="entity-extraction" data-testid="entity-extraction" bind:value={entityProfileId} disabled={submitting || pendingStart !== null}>
        <option value="">None</option>
        {#each entityProfiles as profile (profile.id)}<option value={profile.id}>{profile.name}</option>{/each}
      </select>
      {#if entityProfileId !== '' && collectionTypes !== null}
        {#if collectionTypes.length > 0}
          <p class="hint">Types read: {entityTypeNames.slice(0, -1).join(', ')} and {entityTypeNames[entityTypeNames.length - 1]}.</p>
        {:else}
          <p class="hint">Only the built-in types are read. To also capture types of your own, such as vehicles, define them under People & places before you start.</p>
        {/if}
      {/if}
    {/if}
    {#if previewing}<p role="status">Preparing page summary…</p>{/if}
    {#if preview !== null}
      <section class="summary" aria-label="Reading summary">
        {#if 'files' in preview}
          <ul>{#each preview.files as file (file.path)}<li>{file.path}: {file.pages == null ? file.reason ?? 'page count unknown' : typeof file.documentPages === 'number' && file.documentPages > file.pages ? `${file.pages} of ${file.documentPages} pages will be read` : `${file.pages} pages`}</li>{/each}</ul>
          {#if preview.unreadableFolders?.length}<p>Not imported, because the server could not read the {preview.unreadableFolders.length === 1 ? 'folder' : 'folders'}: {preview.unreadableFolders.join(', ')}</p>{/if}
        {/if}
        {#if keepsText}
          <p>No page is read. The text stays as it is; images are added.</p>
        {:else if usesOwnText}
          <p>No page is read. Each page keeps the document's own text; pages without text are kept without text.</p>
        {:else if nothingToRead}
          <p>No page needs reading; the document keeps its text.</p>
        {:else if importHasNoPagesToRead}
          <p>No pages need image reading; the files will still be imported.</p>
        {:else}
          <p>{shownAtLeast ? 'At least ' : ''}{pageCount ?? 'Unknown'} {pageCount === 1 ? 'page' : 'pages'} will be read{#if !('files' in preview) && documentPageCount !== null && pageCount !== null && documentPageCount > pageCount}{' '}(of {documentPageCount} in the document){/if}.</p>
        {/if}
        {#if explicitPages !== null}<p>Pages to read: {explicitPages.join(', ')}</p>{/if}
        {#if unknownExternalTotal}<p>All pages in the listed files will be sent; total cost is unavailable because the page count is unknown.</p>{/if}
        <p>Destination: {destinationLabel}</p>
        {#if displayedCost}<p>{displayedCost}</p>{/if}
        {#if entityProfileName !== null}<p>People, places and events are extracted from up to {entityUnits} {entityUnits === 1 ? 'unit' : 'units'} with {entityProfileName}.</p>{/if}
      </section>
    {/if}
    {#if error}<p role="alert">{error}</p>{/if}
    </div>
    <div class="actions">
      <button type="button" class="primary" onclick={confirm} disabled={started || submitting || previewing || keepNeedsImages || (pendingStart === null && (preview === null || nothingToRead || !selectedOption?.available))}>{started ? 'Started' : submitting ? 'Starting…' : pendingStart !== null ? 'Retry same start' : confirmationLabel}</button>
      <button type="button" onclick={oncancel} disabled={submitting || pendingStart !== null}>Cancel</button>
    </div>
  </div>
</section>

<style>
  .backdrop { position: fixed; inset: 0; z-index: 20; display: grid; place-items: center; padding: 1rem; background: #0009; }
  .dialog { display: flex; flex-direction: column; width: min(34rem, 100%); max-height: 90vh; overflow: hidden; padding: 0; border: 1px solid #454a4a; border-radius: 0.6rem; background: #202424; color: #f3f3f3; box-shadow: 0 1rem 3rem #0008; }
  .content { display: grid; gap: 0.7rem; min-height: 0; overflow: auto; padding: 1.2rem; }
  h2, p, ul { margin: 0; }
  .summary { display: grid; gap: 0.35rem; padding-top: 0.65rem; border-top: 1px solid #454a4a; }
  .summary ul { padding-left: 1.2rem; max-height: 8rem; overflow: auto; }
  /* Outside the scrolling content, so Cancel stays in view however long the summary or the method names are. */
  .actions { flex: none; display: flex; flex-wrap: wrap; justify-content: end; gap: 0.5rem; padding: 0.8rem 1.2rem; border-top: 1px solid #454a4a; }
  button, select { font: inherit; padding: 0.4rem 0.6rem; }
  select { width: 100%; max-width: 100%; text-overflow: ellipsis; }
  .hint { margin: 0; color: #929997; font-size: 0.82rem; }
  .unavailable { color: #b9bdbc; font-size: 0.82rem; }
  .primary { font-weight: 600; }
</style>
