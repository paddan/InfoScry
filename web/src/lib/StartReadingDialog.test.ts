import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { ImportPreview, ReadingMethodList, RescanPreview, RescanSelection } from './api';
import StartReadingDialog from './StartReadingDialog.svelte';
import * as api from './api';

vi.mock('./api', async (importOriginal) => ({
  ...(await importOriginal<typeof import('./api')>()),
  listReadingMethods: vi.fn(), previewImport: vi.fn(), startImport: vi.fn(),
  previewRescan: vi.fn(), startRescan: vi.fn(),
  listLlmProfiles: vi.fn(), getEntitySettings: vi.fn(), getEntityOntology: vi.fn(),
}));

const methods: ReadingMethodList = { default: 'surya', methods: [
  { method: 'tesseract', label: 'Tesseract', destination: 'this machine', available: true, unavailableReason: null, external: false },
  { method: 'surya', label: 'Surya', destination: 'this machine', available: true, unavailableReason: null, external: false },
  { method: 'llm:p1', label: 'Cloud OCR', destination: 'api.example.com', available: false, unavailableReason: 'Key variable is missing', external: true },
  { method: 'llm:p2', label: 'LLM: Unchecked', destination: 'api.example.com', available: false, unavailableReason: 'This OCR profile has not passed its image check.', external: true },
  { method: 'none', label: "No OCR (use the document's own text)", destination: 'this machine', available: true, unavailableReason: null, external: false },
] };
const importPreview: ImportPreview = {
  files: [{ path: '/data/report.pdf', pages: 48, reason: null }], totalPages: 48, atLeast: false,
  destination: 'this machine', external: false, estimatedCostUsd: null, costBasis: null, previewHash: 'hash-1',
};
const rescanPreview = (over: Partial<RescanPreview> = {}): RescanPreview => ({
  previewId: 'preview-1', documentId: 'doc-1', managedHash: 'hash', snapshot: {} as RescanPreview['snapshot'],
  selection: { mode: 'automatic' },
  pageTotal: 48, externalPageUpperBound: 48, destinations: [], costEstimate: null, costUnavailableReason: null,
  ...over,
});

describe('StartReadingDialog', () => {
  afterEach(() => cleanup());

  beforeEach(() => {
    vi.clearAllMocks();
    vi.mocked(api.listReadingMethods).mockResolvedValue(methods);
    vi.mocked(api.previewImport).mockResolvedValue(importPreview);
    vi.mocked(api.previewRescan).mockResolvedValue(rescanPreview());
    vi.mocked(api.startImport).mockResolvedValue({ job: { id: 'job-1' } as api.JobApiView });
    vi.mocked(api.startRescan).mockResolvedValue({ operationId: 'op-1' } as api.RescanStarted);
    vi.mocked(api.listLlmProfiles).mockResolvedValue({ profiles: [], defaults: {} } as unknown as api.LlmProfiles);
    vi.mocked(api.getEntitySettings).mockResolvedValue({ defaultProfileId: null, version: 1 });
    vi.mocked(api.getEntityOntology).mockResolvedValue({ version: 1, types: [] });
  });

  it('names the folders an import leaves out because they could not be read', async () => {
    vi.mocked(api.previewImport).mockResolvedValue({ ...importPreview, unreadableFolders: ['Archive/locked'] });
    render(StartReadingDialog, { collectionId: 'c', request: { kind: 'import', uploads: [], serverFolder: { root: '0', path: '' }, recursive: true, include: [], exclude: [] }, onstarted: vi.fn(), oncancel: vi.fn() });
    expect(await screen.findByText('Not imported, because the server could not read the folder: Archive/locked')).toBeTruthy();
  });

  it('names the collection types the import extracts', async () => {
    vi.mocked(api.listLlmProfiles).mockResolvedValue({ profiles: [{ id: 'p1', name: 'Local', enabled: true }], defaults: {} } as unknown as api.LlmProfiles);
    vi.mocked(api.getEntitySettings).mockResolvedValue({ defaultProfileId: 'p1', version: 1 });
    vi.mocked(api.getEntityOntology).mockResolvedValue({ version: 1, types: [{ name: 'VEHICLE', description: 'Cars', properties: [] }] });
    render(StartReadingDialog, { collectionId: 'c', request: { kind: 'import', uploads: ['u1'], include: [], exclude: [] }, onstarted: vi.fn(), oncancel: vi.fn() });
    expect(await screen.findByText('Types read: people, organizations, places, events and vehicle.')).toBeTruthy();
    expect(screen.queryByText(/define them under People & places/)).toBeNull();
  });

  it('suggests defining collection types when only the built-in ones exist', async () => {
    vi.mocked(api.listLlmProfiles).mockResolvedValue({ profiles: [{ id: 'p1', name: 'Local', enabled: true }], defaults: {} } as unknown as api.LlmProfiles);
    render(StartReadingDialog, { collectionId: 'c', request: { kind: 'import', uploads: ['u1'], include: [], exclude: [] }, onstarted: vi.fn(), oncancel: vi.fn() });
    const entities = await screen.findByLabelText('Extract people, places and events with') as HTMLSelectElement;
    expect(screen.queryByText(/define them under People & places/)).toBeNull();
    await fireEvent.change(entities, { target: { value: 'p1' } });
    expect(await screen.findByText(/Only the built-in types are read\. To also capture types of your own, such as vehicles, define them under People & places before you start\./)).toBeTruthy();
  });

  it('import dialog sends the entity choice', async () => {
    vi.mocked(api.listLlmProfiles).mockResolvedValue({ profiles: [{ id: 'p1', name: 'Local', enabled: true }], defaults: {} } as unknown as api.LlmProfiles);
    vi.mocked(api.getEntitySettings).mockResolvedValue({ defaultProfileId: 'p1', version: 1 });
    render(StartReadingDialog, { collectionId: 'c', request: { kind: 'import', uploads: ['u1'], include: [], exclude: [] }, onstarted: vi.fn(), oncancel: vi.fn() });
    const entities = await screen.findByLabelText('Extract people, places and events with') as HTMLSelectElement;
    await waitFor(() => expect(entities.value).toBe('p1'));
    expect(await screen.findByText('People, places and events are extracted from up to 48 units with Local.')).toBeTruthy();
    await fireEvent.click(screen.getByRole('button', { name: 'Read 48 pages with Surya' }));
    await waitFor(() => expect(api.startImport).toHaveBeenCalledWith(expect.objectContaining({ entityExtraction: { profileId: 'p1', approvedUnits: 48 } })));
  });

  it('None extracts no people, places or events', async () => {
    vi.mocked(api.listLlmProfiles).mockResolvedValue({ profiles: [{ id: 'p1', name: 'Local', enabled: true }], defaults: {} } as unknown as api.LlmProfiles);
    render(StartReadingDialog, { collectionId: 'c', request: { kind: 'import', uploads: ['u1'], include: [], exclude: [] }, onstarted: vi.fn(), oncancel: vi.fn() });
    const entities = await screen.findByLabelText('Extract people, places and events with') as HTMLSelectElement;
    expect(entities.value).toBe('');
    await fireEvent.click(await screen.findByRole('button', { name: 'Read 48 pages with Surya' }));
    await waitFor(() => expect(api.startImport).toHaveBeenCalled());
    expect(vi.mocked(api.startImport).mock.calls[0][0]).not.toHaveProperty('entityExtraction');
  });

  it('preselects the collection default, shows unavailable reasons and previews the selected method', async () => {
    render(StartReadingDialog, { collectionId: 'c', request: { kind: 'import', uploads: ['u1'], include: [], exclude: [] }, onstarted: vi.fn(), oncancel: vi.fn() });
    const select = await screen.findByLabelText('Reading method') as HTMLSelectElement;
    await waitFor(() => expect(select.value).toBe('surya'));
    expect((screen.getByRole('option', { name: 'Cloud OCR — unavailable' }) as HTMLOptionElement).disabled).toBe(true);
    // The reason is shown beside the list instead of inside the option, which keeps the select narrow.
    expect(screen.getByText('Cloud OCR: Key variable is missing')).toBeTruthy();
    // A profile that has not passed its image check cannot be used, so it is not listed at all.
    expect(screen.queryByRole('option', { name: /Unchecked/ })).toBeNull();
    expect(screen.queryByText(/image check/)).toBeNull();
    expect(api.previewImport).toHaveBeenLastCalledWith({ collection: 'c', uploads: ['u1'], include: [], exclude: [], method: 'surya' });
    await fireEvent.change(select, { target: { value: 'tesseract' } });
    await waitFor(() => expect(api.previewImport).toHaveBeenLastCalledWith(expect.objectContaining({ method: 'tesseract' })));
  });

  it('shows the methods at once and lets the reader change method while a slow summary is prepared', async () => {
    let finishSlow: (preview: ImportPreview) => void = () => {};
    vi.mocked(api.previewImport)
      .mockImplementationOnce(() => new Promise((resolve) => { finishSlow = resolve; }))
      .mockResolvedValueOnce({ ...importPreview, totalPages: 12, previewHash: 'hash-2' });
    render(StartReadingDialog, { collectionId: 'c', request: { kind: 'import', uploads: ['u1'], include: [], exclude: [] }, onstarted: vi.fn(), oncancel: vi.fn() });
    const select = await screen.findByLabelText('Reading method') as HTMLSelectElement;
    expect(screen.queryByText('Loading reading methods…')).toBeNull();
    expect(screen.getByText('Preparing page summary…')).toBeTruthy();
    expect(select.disabled).toBe(false);
    await fireEvent.change(select, { target: { value: 'tesseract' } });
    await screen.findByRole('button', { name: 'Read 12 pages with Tesseract' });
    // The summary for the method the reader left must not replace the current one.
    finishSlow(importPreview);
    await new Promise((resolve) => setTimeout(resolve, 0));
    expect(screen.getByRole('button', { name: 'Read 12 pages with Tesseract' })).toBeTruthy();
  });

  it('names the confirmed method and page total and submits once with the preview hash', async () => {
    const onstarted = vi.fn();
    render(StartReadingDialog, { collectionId: 'c', request: { kind: 'import', uploads: ['u1'], include: [], exclude: [] }, onstarted, oncancel: vi.fn() });
    const confirm = await screen.findByRole('button', { name: 'Read 48 pages with Surya' });
    await fireEvent.click(confirm);
    await fireEvent.click(confirm);
    await waitFor(() => expect(api.startImport).toHaveBeenCalledTimes(1));
    expect(api.startImport).toHaveBeenCalledWith(expect.objectContaining({ method: 'surya', previewHash: 'hash-1' }));
    expect(vi.mocked(api.startImport).mock.calls[0][0].requestId).toMatch(/.+/);
    expect(onstarted).toHaveBeenCalledTimes(1);
  });

  it('explains the all-pages scope and hides an exact cost when the external page count is unknown', async () => {
    vi.mocked(api.listReadingMethods).mockResolvedValue({
      default: 'llm:p1', methods: [{ ...methods.methods[2], available: true, unavailableReason: null }],
    });
    vi.mocked(api.previewImport).mockResolvedValue({ ...importPreview, files: [{ path: '/data/report.pdf', pages: null, reason: 'page count unknown' }], atLeast: true, external: true, destination: 'api.example.com', estimatedCostUsd: 3.25, costBasis: 'estimated from 48 pages' });
    render(StartReadingDialog, { collectionId: 'c', request: { kind: 'import', uploads: ['u1'], include: [], exclude: [] }, onstarted: vi.fn(), oncancel: vi.fn() });
    await screen.findByRole('button', { name: 'Send at least 48 pages to api.example.com with Cloud OCR' });
    expect(screen.getByText('All pages in the listed files will be sent; total cost is unavailable because the page count is unknown.')).toBeTruthy();
    expect(screen.queryByText(/\$3\.2500/)).toBeNull();
  });

  it('re-previews a stale preview and explains why', async () => {
    vi.mocked(api.startImport).mockRejectedValueOnce(new api.ApiError('PREVIEW_STALE', 'stale'));
    render(StartReadingDialog, { collectionId: 'c', request: { kind: 'import', uploads: ['u1'], include: [], exclude: [] }, onstarted: vi.fn(), oncancel: vi.fn() });
    await fireEvent.click(await screen.findByRole('button', { name: 'Read 48 pages with Surya' }));
    expect(await screen.findByText('The files changed; review the summary again.')).toBeTruthy();
    await waitFor(() => expect(api.previewImport).toHaveBeenCalledTimes(2));
  });

  it('refreshes a stale rescan preview using the server code', async () => {
    vi.mocked(api.startRescan).mockRejectedValueOnce(new api.ApiError('STALE_RESCAN_PREVIEW', 'stale', 409));
    render(StartReadingDialog, { collectionId: 'c', request: { kind: 'rescan', documentId: 'doc-1' }, onstarted: vi.fn(), oncancel: vi.fn() });

    await fireEvent.click(await screen.findByRole('button', { name: 'Read 48 pages with Surya' }));

    expect(await screen.findByText('The document changed; review the summary again.')).toBeTruthy();
    await waitFor(() => expect(api.previewRescan).toHaveBeenCalledTimes(2));
  });

  it('shows how many pages of each file will be read when the document has more', async () => {
    vi.mocked(api.previewImport).mockResolvedValueOnce({
      ...importPreview,
      files: [{ path: '/data/report.pdf', pages: 12, reason: null, documentPages: 48 }],
      totalPages: 12,
    });
    render(StartReadingDialog, { collectionId: 'c', request: { kind: 'import', uploads: ['u1'], include: [], exclude: [] }, onstarted: vi.fn(), oncancel: vi.fn() });

    expect(await screen.findByText('/data/report.pdf: 12 of 48 pages will be read')).toBeTruthy();
    expect(await screen.findByRole('button', { name: 'Read 12 pages with Surya' })).toBeTruthy();
  });

  it('keeps the plain per-file count when every page of the file is read', async () => {
    vi.mocked(api.previewImport).mockResolvedValueOnce({
      ...importPreview,
      files: [{ path: '/data/report.pdf', pages: 48, reason: null, documentPages: 48 }],
    });
    render(StartReadingDialog, { collectionId: 'c', request: { kind: 'import', uploads: ['u1'], include: [], exclude: [] }, onstarted: vi.fn(), oncancel: vi.fn() });

    expect(await screen.findByText('/data/report.pdf: 48 pages')).toBeTruthy();
    expect(screen.queryByText(/will be read \(of/)).toBeNull();
  });

  it('says how many pages of the document a rescan reads', async () => {
    vi.mocked(api.previewRescan).mockResolvedValueOnce(rescanPreview({ pageTotal: 12, externalPageUpperBound: 12, documentPages: 48 }));
    render(StartReadingDialog, { collectionId: 'c', request: { kind: 'rescan', documentId: 'doc-1' }, onstarted: vi.fn(), oncancel: vi.fn() });

    const summary = await screen.findByText(/12 pages will be read/);
    expect(summary.textContent?.replace(/\s+/g, ' ').trim()).toBe('12 pages will be read (of 48 in the document).');
  });

  it('keeps the explicit page set when changing methods and confirms one-based pages', async () => {
    const selection: RescanSelection = { mode: 'explicit', ordinals: [0, 6] };
    vi.mocked(api.previewRescan).mockImplementation(async (_collection, _document, method, passedSelection) => rescanPreview({
      method, selection: passedSelection ?? { mode: 'automatic' }, pageTotal: 2, documentPages: 48,
      external: method === 'llm:p1', destination: method === 'llm:p1' ? 'api.example.com' : 'this machine',
      costEstimate: method === 'llm:p1' ? { amountUsd: 0.04, basis: '2 pages' } : null,
    }));
    vi.mocked(api.listReadingMethods).mockResolvedValue({ default: 'surya', methods: [
      methods.methods[1], { ...methods.methods[2], available: true, unavailableReason: null },
    ] });
    render(StartReadingDialog, {
      collectionId: 'c', request: { kind: 'rescan', documentId: 'doc-1', selection },
      onstarted: vi.fn(), oncancel: vi.fn(),
    });
    expect(await screen.findByRole('button', { name: 'Read pages 1, 7 with Surya' })).toBeTruthy();
    await fireEvent.change(await screen.findByLabelText('Reading method'), { target: { value: 'llm:p1' } });
    expect(await screen.findByRole('button', { name: 'Send pages 1, 7 to api.example.com with Cloud OCR' })).toBeTruthy();
    expect(screen.getByText('Pages to read: 1, 7')).toBeTruthy();
    expect(api.previewRescan).toHaveBeenLastCalledWith('c', 'doc-1', 'llm:p1', selection, 'off');
  });

  it('retries an uncertain explicit start with the same preview and request id', async () => {
    vi.mocked(api.previewRescan).mockResolvedValue(rescanPreview({
      selection: { mode: 'explicit', ordinals: [0, 6] }, pageTotal: 2, documentPages: 48,
    }));
    vi.mocked(api.startRescan).mockRejectedValueOnce(new Error('network timeout'))
      .mockResolvedValueOnce({ operationId: 'op-1' } as api.RescanStarted);
    render(StartReadingDialog, {
      collectionId: 'c', request: { kind: 'rescan', documentId: 'doc-1', selection: { mode: 'explicit', ordinals: [0, 6] } },
      onstarted: vi.fn(), oncancel: vi.fn(),
    });
    await fireEvent.click(await screen.findByRole('button', { name: 'Read pages 1, 7 with Surya' }));
    expect(await screen.findByText(/Retry this exact start/)).toBeTruthy();
    await fireEvent.click(screen.getByRole('button', { name: 'Retry same start' }));
    await waitFor(() => expect(api.startRescan).toHaveBeenCalledTimes(2));
    expect(vi.mocked(api.startRescan).mock.calls[1]).toEqual(vi.mocked(api.startRescan).mock.calls[0]);
    expect(api.previewRescan).toHaveBeenCalledTimes(1);
  });

  it('says plainly when a rescan has no page to read', async () => {
    vi.mocked(api.previewRescan).mockResolvedValueOnce(rescanPreview({ pageTotal: null, externalPageUpperBound: null, documentPages: 3 }));
    render(StartReadingDialog, { collectionId: 'c', request: { kind: 'rescan', documentId: 'doc-1' }, onstarted: vi.fn(), oncancel: vi.fn() });

    expect(await screen.findByText('No page needs reading; the document keeps its text.')).toBeTruthy();
    expect(screen.queryByText(/Unknown pages/)).toBeNull();
  });

  it('shows zero pages and disables confirming a rescan when every page keeps its text', async () => {
    vi.mocked(api.previewRescan).mockResolvedValueOnce(rescanPreview({ pageTotal: 0, externalPageUpperBound: 0, documentPages: 3 }));
    render(StartReadingDialog, { collectionId: 'c', request: { kind: 'rescan', documentId: 'doc-1' }, onstarted: vi.fn(), oncancel: vi.fn() });

    expect(await screen.findByText('No page needs reading; the document keeps its text.')).toBeTruthy();
    const confirm = screen.getByRole('button', { name: 'No pages to read' }) as HTMLButtonElement;
    expect(confirm.disabled).toBe(true);
    await fireEvent.click(confirm);
    expect(api.startRescan).not.toHaveBeenCalled();
  });

  it('imports with No OCR, saying that no page is read', async () => {
    vi.mocked(api.previewImport).mockResolvedValue({
      ...importPreview,
      files: [{ path: '/data/report.pdf', pages: 0, reason: null, documentPages: 3 }],
      totalPages: 0,
    });
    const onstarted = vi.fn();
    render(StartReadingDialog, { collectionId: 'c', request: { kind: 'import', uploads: ['u1'], include: [], exclude: [] }, onstarted, oncancel: vi.fn() });
    const select = await screen.findByLabelText('Reading method') as HTMLSelectElement;
    await fireEvent.change(select, { target: { value: 'none' } });
    await waitFor(() => expect(api.previewImport).toHaveBeenLastCalledWith(expect.objectContaining({ method: 'none' })));

    expect(await screen.findByText('No page is read. Each page keeps the document\'s own text; pages without text are kept without text.')).toBeTruthy();
    expect(screen.getByText('/data/report.pdf: 0 of 3 pages will be read')).toBeTruthy();
    const confirm = screen.getByRole('button', { name: "Import with the document's own text" }) as HTMLButtonElement;
    expect(confirm.disabled).toBe(false);
    await fireEvent.click(confirm);
    await waitFor(() => expect(api.startImport).toHaveBeenCalledWith(expect.objectContaining({ method: 'none' })));
  });

  it('scans again with No OCR although no page is read', async () => {
    vi.mocked(api.previewRescan).mockResolvedValue(rescanPreview({ pageTotal: 0, externalPageUpperBound: 0, documentPages: 3 }));
    render(StartReadingDialog, { collectionId: 'c', request: { kind: 'rescan', documentId: 'doc-1' }, onstarted: vi.fn(), oncancel: vi.fn() });
    const select = await screen.findByLabelText('Reading method') as HTMLSelectElement;
    await fireEvent.change(select, { target: { value: 'none' } });

    expect(await screen.findByText('No page is read. Each page keeps the document\'s own text; pages without text are kept without text.')).toBeTruthy();
    const confirm = await screen.findByRole('button', { name: "Use the document's own text" }) as HTMLButtonElement;
    expect(confirm.disabled).toBe(false);
    await fireEvent.click(confirm);
    await waitFor(() => expect(api.startRescan).toHaveBeenCalledTimes(1));
  });

  it('still imports files when no page needs image reading', async () => {
    vi.mocked(api.previewImport).mockResolvedValueOnce({
      ...importPreview,
      files: [{ path: '/data/digital.pdf', pages: 0, reason: null, documentPages: 1 }],
      totalPages: 0,
    });
    const onstarted = vi.fn();
    render(StartReadingDialog, { collectionId: 'c', request: { kind: 'import', uploads: ['u1'], include: [], exclude: [] }, onstarted, oncancel: vi.fn() });

    expect(await screen.findByText('No pages need image reading; the files will still be imported.')).toBeTruthy();
    const confirm = screen.getByRole('button', { name: 'Import without image reading' }) as HTMLButtonElement;
    expect(confirm.disabled).toBe(false);
    await fireEvent.click(confirm);
    await waitFor(() => expect(api.startImport).toHaveBeenCalledTimes(1));
    expect(onstarted).toHaveBeenCalledTimes(1);
  });

  it('replays the exact start body after a lost response and blocks method changes or closing', async () => {
    vi.mocked(api.startImport).mockRejectedValueOnce(new TypeError('NetworkError'));
    const onstarted = vi.fn();
    const oncancel = vi.fn();
    render(StartReadingDialog, { collectionId: 'c', request: { kind: 'import', uploads: ['u1'], include: [], exclude: [] }, onstarted, oncancel });

    await fireEvent.click(await screen.findByRole('button', { name: 'Read 48 pages with Surya' }));
    await screen.findByRole('alert');

    const method = screen.getByLabelText('Reading method') as HTMLSelectElement;
    const cancel = screen.getByRole('button', { name: 'Cancel' });
    expect(method.disabled).toBe(true);
    expect(cancel.hasAttribute('disabled')).toBe(true);
    expect(screen.getByText(/Retry this exact start/)).toBeTruthy();
    await fireEvent.change(method, { target: { value: 'tesseract' } });
    await fireEvent.click(screen.getByRole('button', { name: 'Retry same start' }));

    await waitFor(() => expect(api.startImport).toHaveBeenCalledTimes(2));
    expect(vi.mocked(api.startImport).mock.calls[1][0]).toEqual(vi.mocked(api.startImport).mock.calls[0][0]);
    expect(api.previewImport).toHaveBeenCalledTimes(1);
    expect(oncancel).not.toHaveBeenCalled();
    expect(onstarted).toHaveBeenCalledTimes(1);
  });

  it('traps Tab in the dialog and restores focus to the opener when closed', async () => {
    const opener = document.createElement('button');
    document.body.append(opener);
    opener.focus();
    const { unmount } = render(StartReadingDialog, { collectionId: 'c', request: { kind: 'import', uploads: ['u1'], include: [], exclude: [] }, onstarted: vi.fn(), oncancel: vi.fn() });
    const dialog = await screen.findByTestId('start-reading-dialog');
    const method = await screen.findByLabelText('Reading method');
    const cancel = screen.getByRole('button', { name: 'Cancel' });

    expect(document.activeElement).toBe(screen.getByRole('heading', { name: 'Start import' }));
    cancel.focus();
    await fireEvent.keyDown(dialog, { key: 'Tab' });
    expect(document.activeElement).toBe(method);
    await fireEvent.keyDown(dialog, { key: 'Tab', shiftKey: true });
    expect(document.activeElement).toBe(cancel);

    await unmount();
    expect(document.activeElement).toBe(opener);
    opener.remove();
  });

  const rescanMethods: ReadingMethodList = { ...methods, methods: [
    ...methods.methods,
    { method: 'keep', label: 'Keep current text', destination: 'this machine', available: true, unavailableReason: null, external: false },
  ] };

  it('pre-fills Extract images from the collection default and sends the chosen value with an import', async () => {
    render(StartReadingDialog, { collectionId: 'c', defaultImageExtraction: 'embedded', request: { kind: 'import', uploads: ['u1'], include: [], exclude: [] }, onstarted: vi.fn(), oncancel: vi.fn() });
    const images = await screen.findByLabelText('Extract images') as HTMLSelectElement;
    expect(images.value).toBe('embedded');
    expect(Array.from(images.options).map((option) => option.text)).toEqual(['Off', 'Embedded images', 'Embedded + regions from scanned pages']);
    await fireEvent.change(images, { target: { value: 'all' } });
    await fireEvent.click(await screen.findByRole('button', { name: 'Read 48 pages with Surya' }));
    await waitFor(() => expect(api.startImport).toHaveBeenCalledWith(expect.objectContaining({ imageExtraction: 'all' })));
  });

  it('offers Keep current text for a rescan, and it needs images on', async () => {
    vi.mocked(api.listReadingMethods).mockImplementation(async (_id, purpose) => (purpose === 'rescan' ? rescanMethods : methods));
    render(StartReadingDialog, { collectionId: 'c', request: { kind: 'rescan', documentId: 'doc-1' }, onstarted: vi.fn(), oncancel: vi.fn() });
    const select = await screen.findByLabelText('Reading method') as HTMLSelectElement;
    expect(api.listReadingMethods).toHaveBeenCalledWith('c', 'rescan');
    await fireEvent.change(select, { target: { value: 'keep' } });
    expect(await screen.findByText('Choose which images to extract.')).toBeTruthy();
    const start = screen.getByRole('button', { name: 'Extract images and keep the current text' }) as HTMLButtonElement;
    expect(start.disabled).toBe(true);
    await fireEvent.change(screen.getByLabelText('Extract images'), { target: { value: 'embedded' } });
    await waitFor(() => expect(api.previewRescan).toHaveBeenLastCalledWith('c', 'doc-1', 'keep', undefined, 'embedded'));
    await waitFor(() => expect((screen.getByRole('button', { name: 'Extract images and keep the current text' }) as HTMLButtonElement).disabled).toBe(false));
    expect(screen.queryByText('Choose which images to extract.')).toBeNull();
  });

  it('does not list Keep current text for an import', async () => {
    render(StartReadingDialog, { collectionId: 'c', request: { kind: 'import', uploads: ['u1'], include: [], exclude: [] }, onstarted: vi.fn(), oncancel: vi.fn() });
    await screen.findByLabelText('Reading method');
    expect(api.listReadingMethods).toHaveBeenCalledWith('c');
    expect(screen.queryByRole('option', { name: 'Keep current text' })).toBeNull();
  });
});
