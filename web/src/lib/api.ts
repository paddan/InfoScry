/**
 * The typed client for InfoScry's API.
 *
 * Same-origin only: the server offers no cross-origin access, so this client never builds a URL and never
 * needs CORS. The browser is signed in with an HttpOnly session cookie the page cannot read; mutations also
 * carry the session's CSRF token, which `/api/session` and sign-in hand out. Personal access tokens are the
 * CLI's credential and are shown here only once, when they are created.
 */


/** Which reader a collection's OCR uses; `LLM` reads page images through an OCR profile. */
export type OcrEngine = 'TESSERACT' | 'SURYA' | 'LLM' | 'NONE';

/** Whether a reading only fills pages with no text, or also checks and improves text that exists. */
export type OcrImportMode = 'FILL_MISSING' | 'CHECK_AND_IMPROVE';

/** A person, as attribution names them. */
export type UserRef = { id: string; displayName: string };

/** "Erik just now", "Erik on 4 Nov 2026": who did something and when, for the line beside a record. */
export function attribution(who: UserRef | null | undefined, when: string | null | undefined, now: Date = new Date()): string | null {
  if (!who) return null;
  if (!when) return who.displayName;
  const at = new Date(when);
  if (Number.isNaN(at.getTime())) return who.displayName;
  if (now.getTime() - at.getTime() < 60_000) return `${who.displayName} just now`;
  return `${who.displayName} on ${at.toLocaleDateString('en-GB', { day: 'numeric', month: 'short', year: 'numeric' })}`;
}

export type Collection = {
  id: string;
  name: string;
  language: string;
  defaultMethod: string | null;
  createdAt: string;
  updatedAt: string;
  description?: string | null;
  lifecycle: 'ACTIVE' | 'DELETING';
  /** Documents the collection holds; the listing route counts them, a read by id reports `0`. */
  documentCount: number;
  /** Counts every change to the collection's settings; sent back with a settings edit. */
  version?: number;
  /** Who last changed the collection's settings. */
  updatedBy?: UserRef | null;
  /** The signed-in user's role here; absent from servers and fixtures that do not send it (treated as owner). */
  callerRole?: 'OWNER' | 'EDITOR' | 'READER' | null;
  /** How much imagery an import or rescan extracts unless told otherwise; absent means `off`. */
  defaultImageExtraction?: ImageExtraction;
};

/** How much of a document's imagery an import or rescan extracts. */
export type ImageExtraction = 'off' | 'embedded' | 'all';

function decodeImageExtraction(value: unknown): ImageExtraction | undefined {
  const mode = typeof value === 'string' ? value.toLowerCase() : '';
  return mode === 'off' || mode === 'embedded' || mode === 'all' ? mode : undefined;
}

/** Current servers still serialize the persisted OCR engine/profile pair; newer ones may also send its method id. */
type CollectionResponse = Omit<Collection, 'language' | 'defaultMethod' | 'defaultImageExtraction'> & {
  /** The server may spell the mode in either case. */
  defaultImageExtraction?: string;
  language?: string;
  defaultMethod?: string | null;
  ocrLanguages?: string;
  ocrEngine?: OcrEngine;
  ocrTranscriptionProfileId?: string | null;
  ocrImportMode?: OcrImportMode;
  ocrReviewProfileId?: string | null;
  ocrExternalPageLimit?: number;
};

/** Converts the server's collection JSON once at the API boundary into the reading-method model used by the UI. */
function decodeCollection(response: CollectionResponse): Collection {
  const {
    language,
    defaultMethod,
    ocrLanguages,
    ocrEngine,
    ocrTranscriptionProfileId,
    ocrImportMode: _ocrImportMode,
    ocrReviewProfileId: _ocrReviewProfileId,
    ocrExternalPageLimit: _ocrExternalPageLimit,
    defaultImageExtraction,
    ...fields
  } = response;
  const derivedMethod = ocrEngine === 'SURYA'
    ? 'surya'
    : ocrEngine === 'NONE'
      ? 'none'
      : ocrEngine === 'LLM' && ocrTranscriptionProfileId
      ? `llm:${ocrTranscriptionProfileId}`
      : 'tesseract';
  const images = decodeImageExtraction(defaultImageExtraction);
  return {
    ...fields,
    language: language ?? ocrLanguages ?? 'eng',
    defaultMethod: defaultMethod === undefined ? derivedMethod : defaultMethod,
    ...(images === undefined ? {} : { defaultImageExtraction: images }),
  };
}

/** The lifecycle of a job record; stages inside a running job are reported separately. */
export type JobState = 'QUEUED' | 'RUNNING' | 'COMPLETE' | 'FAILED' | 'CANCELLED';

export type JobType = 'IMPORT' | 'REINDEX' | 'RETRY' | 'RESCAN' | 'SELECTABLE_PDF' | 'IMAGE_RESCAN' | 'ENTITY_EXTRACTION';

/**
 * One persistent job. Optional fields may be absent from the wire (nulls are omitted), so callers
 * treat `collectionId`, `stage`, `currentItem` and `errorCode` as possibly undefined.
 */
export type JobApiView = {
  /** Who started the job, and who asked to cancel it. */
  startedBy?: UserRef | null;
  cancelledBy?: UserRef | null;
  id: string;
  type: JobType;
  state: JobState;
  createdAt: string;
  updatedAt: string;
  collectionId?: string | null;
  stage?: string | null;
  /** The file the job is working on now, as its own name; never the path it was selected from. */
  currentItem?: string | null;
  /** Committed units of the currently read document, separate from file counts. */
  currentProgress?: DocumentProgressView | null;
  completed: number;
  total: number;
  errorCode?: string | null;
  cancelRequested: boolean;
  /** The collection-wide image rescan that started this rescan, when one did. */
  parentJobId?: string | null;
};

/** Names used by the reading workflow contract for the existing row and run records. */
export type DocumentSummary = DocumentApiRow;
export type JobSummary = JobApiView;

/**
 * What one selected file ended as. `PENDING` is a queued file whose work has not finished: an import that
 * is still copying, or a file that never became a document, stays visible as an item rather than as a row.
 */
export type ImportItemOutcome = 'PENDING' | 'IMPORTED' | 'DUPLICATE' | 'FAILED' | 'CANCELLED';

/**
 * One source file of an import, and what happened to it. Nulls are omitted from the wire.
 *
 * Only the file's own name crosses, never the absolute path it was selected from: this is a management
 * read of the durable import history, and the archive's stored source path stays behind it.
 */
export type ImportItemApiView = {
  id: string;
  jobId: string;
  documentId: string | null;
  sourceName?: string | null;
  outcome: ImportItemOutcome;
  errorCode?: string | null;
  errorMessage?: string | null;
  createdAt: string;
  updatedAt: string;
};

export type SearchMode = 'KEYWORD' | 'SEMANTIC' | 'HYBRID';
export type SearchFilters = {
  mediaType?: string;
  path?: string;
  text?: string;
  from?: string;
  until?: string;
  status?: string;
  ocrOnly?: boolean;
};

export type SearchHit = {
  collectionId: string;
  documentId: string;
  title: string;
  unitId: string;
  chunkOrdinal: number;
  text: string;
  highlighted: string | null;
  locator: unknown;
  locatorLabel: string;
  matchedBy: string[];
  /** The revision the hit's text came from; absent when the row belongs to no revision. */
  revisionId?: string;
};

export type SearchResponse = {
  hits: SearchHit[];
  staleFiltered: number;
  /** The glossary groups the search also searched; empty when none applied. */
  expandedWith: GlossaryGroup[];
  /** True when some alternatives were left out to keep the query within its bound. */
  expansionTruncated: boolean;
};

export type AskEvidence = {
  id: string;
  documentId: string;
  unitId: string;
  locator: unknown;
  locatorLabel: string;
  /**
   * The revision this excerpt was read from, or absent when the citation cannot be placed in one.
   *
   * An absent value is the server saying "revision unknown": its excerpt belongs to a reading nobody
   * recorded, so opening the source without a revision is the only thing left to show.
   */
  revisionId?: string;
  /** The excerpt as the citation saved it; absent on a live citation, which has none to save. */
  excerpt?: string;
  /** The name the reader knows the cited document by: its title, else its file name. */
  documentTitle: string;
};

export type AskEvent =
  | { type: 'delta'; text: string }
  | { type: 'usage'; inputTokens: number; outputTokens: number }
  | { type: 'citation'; id: string; valid: boolean }
  | { type: 'done'; text: string; evidence: AskEvidence[]; conversationId?: string }
  | { type: 'error'; code: string; message: string };

/**
 * One answer the server kept: the question asked, the answer it produced, the sources it cited, and
 * what it cost. The title was written from the opening question and always carries a value the
 * server fell back to, so a row never has to handle an empty label.
 */
export type AskHistoryEntry = {
  id: string;
  createdAt: string;
  question: string;
  title: string;
  /** The name of the prompt the answer was written with; Default's name when none was chosen. */
  promptName: string;
  answer: string;
  evidence: AskEvidence[];
  inputTokens: number;
  outputTokens: number;
  costUsd: number;
};

export type InvestigateEvidence = AskEvidence & { locatorLabel: string };
export type InvestigateMessage = { role: 'user' | 'assistant'; text: string };
export type InvestigateActivity = { name: string; resultCode: string; durationMs: number };
export type InvestigationSummary = { id: string; createdAt: string; question: string; title: string; promptName: string };
export type InvestigationHistory = {
  id: string;
  messages: InvestigateMessage[];
  evidence: InvestigateEvidence[];
  inputTokens: number;
  outputTokens: number;
  costUsd: number;
  activity: InvestigateActivity[];
};
export type InvestigateEvent =
  | { type: 'started'; id: string; resolvedLimits?: ResolvedInvestigationLimits }
  | { type: 'delta'; text: string }
  | { type: 'tool'; callId: string; name: string; arguments?: string; resultCode?: string; durationMs?: number }
  | { type: 'usage'; inputTokens: number; outputTokens: number }
  | { type: 'citation'; id: string; valid: boolean }
  | { type: 'limit'; code: string; message: string }
  | { type: 'answer-start' }
  | { type: 'done'; text: string; evidence?: InvestigateEvidence[] }
  | { type: 'error'; code: string; message: string };

export type LlmProfilePrice = {
  name: string;
  inputPricePerMillion: number;
  outputPricePerMillion: number;
  /** The recorded measurement; absent or null means the profile was never measured for tool calling. */
  toolCallingMeasured?: boolean | null;
  capabilityCheckedAt?: string | null;
};

export type EffortLevel = 'LOW' | 'MEDIUM' | 'HIGH' | 'XHIGH';
export type ResolvedInvestigationLimits = { maxToolRounds: number; maxToolCalls: number; maxTurnSeconds: number };
export type NativeReasoning = { type: 'None' } | { type: 'AnthropicThinkingBudget'; tokens: number }
  | { type: 'OpenAiReasoningEffort'; value: 'low' | 'medium' | 'high' };
export type EffortPreset = { limits: ResolvedInvestigationLimits; reasoning: NativeReasoning };

export type LlmProvider = 'OPENAI_COMPATIBLE' | 'ANTHROPIC';

export type LlmProfile = {
  id: string;
  name: string;
  provider: LlmProvider;
  endpoint: string;
  model: string;
  contextWindow: number;
  maxOutputTokens: number;
  inputPricePerMillion: number;
  outputPricePerMillion: number;
  cacheReadPricePerMillion: number;
  enabled: boolean;
  apiKeyEnvironmentVariable: string | null;
  keyAvailable: boolean;
  toolCallingMeasured: boolean | null;
  capabilityCheckedAt: string | null;
  effortOverrides?: Partial<Record<EffortLevel, EffortPreset>> | null;
};

/** The fields a profile mutation accepts; the server owns id and capability measurements. */
export type LlmProfileInput = Omit<LlmProfile, 'id' | 'keyAvailable' | 'toolCallingMeasured' | 'capabilityCheckedAt'>;

/** Whether dispatching to an OCR profile sends page images off this machine. */
export type OcrEndpointScope = 'LOCAL' | 'EXTERNAL';

/**
 * One OCR profile as the server shows it: the profile and the revision it currently reads through.
 * Profiles are selected as a reading method by a collection.
 * `keyAvailable` is presence of the named environment variable only; no key value is ever returned.
 */
export type OcrProfile = {
  id: string;
  name: string;
  enabled: boolean;
  revisionId: string;
  sequence: number;
  provider: LlmProvider;
  endpoint: string;
  scope: OcrEndpointScope;
  model: string;
  contextWindow: number;
  maxOutputTokens: number;
  inputPricePerMillion: number;
  outputPricePerMillion: number;
  apiKeyEnvironmentVariable: string | null;
  keyAvailable: boolean;
  /** null: never measured; the measurement is a synthetic-image check, not a declaration. */
  imageCapabilityMeasured: boolean | null;
  imageCapabilityCheckedAt: string | null;
  /** The LLM profile this profile was copied from; absent or null for an OCR profile made directly. */
  sourceLlmProfileId?: string | null;
};

/** The complete next state of a profile; an edit is a new revision, so there is no sparse update. */
export type OcrProfileInput = Pick<
  OcrProfile,
  | 'name'
  | 'provider'
  | 'endpoint'
  | 'model'
  | 'contextWindow'
  | 'maxOutputTokens'
  | 'inputPricePerMillion'
  | 'outputPricePerMillion'
  | 'enabled'
  | 'apiKeyEnvironmentVariable'
>;

/** What one capability check measured, with the profile as it now stands. */
export type OcrProfileProbe = {
  profile: OcrProfile;
  supported: boolean;
  modelVersion: string | null;
  errorCode: string | null;
  errorMessage?: string | null;
  statusCode?: number | null;
};

export type LlmDefaults = { ASK: string | null; INVESTIGATE: string | null };

export type LlmProfiles = { profiles: LlmProfile[]; defaults: LlmDefaults };

/** One curated provider configuration the Admin view offers as a preset. */
export type LlmPreset = {
  id: string;
  label: string;
  provider: LlmProvider;
  endpoint: string;
  apiKeyEnvironmentVariable: string | null;
};

/** One model a provider lists, with the fields a profile may adopt; null means unknown. */
export type LlmCatalogModel = {
  id: string;
  contextWindow: number | null;
  maxOutputTokens: number | null;
  inputPricePerMillion: number | null;
  outputPricePerMillion: number | null;
  cacheReadPricePerMillion: number | null;
  priceKnown: boolean;
  /** Whether the model accepts image input; null when the catalog does not say, which is not "no". */
  imageInput: boolean | null;
};

export type LlmCatalog = { live: boolean; models: LlmCatalogModel[] };

export type SourceContentResponse = {
  id: string;
  documentId: string;
  ordinal: number;
  locator: unknown;
  text: string;
  offset: number;
  totalChars: number;
  /** OCR text quality, 0-100 (higher is cleaner); absent when unknown. */
  qualityScore?: number;
  truncated: boolean;
  /** The revision the text was read from; absent when the live reading was served. */
  revisionId?: string;
  /** The unit before and after this one in the document; absent at the ends and on a revision-pinned read. */
  previousId?: string;
  nextId?: string;
  /** This unit's 1-based place among [unitCount]; absent on a revision-pinned read. */
  position?: number;
  unitCount?: number;
  /** The page's structure, absent when the text has none. Ranges are in this response's `text`, shifted by `offset`. */
  structure?: StructureView;
  /** True when the collection's corrections changed this unit's text; its reading can be shown. */
  hasReading?: boolean;
};

/** Kinds the parsers emit, as the server names them (the enum's name). */
export type StructureBlockKind =
  | 'HEADING' | 'PARAGRAPH' | 'LIST_ITEM' | 'TABLE' | 'FORMULA' | 'CODE'
  | 'CAPTION' | 'FOOTNOTE' | 'PAGE_HEADER' | 'PAGE_FOOTER' | 'FIGURE';

export type StructureCellView = {
  header: boolean;
  rowSpan: number;
  colSpan: number;
  start: number;
  end: number;
};

export type StructureRowView = { cells: StructureCellView[] };

/** One block of a page, clamped to the served window: `text.slice(start, end)` is its text in that window. */
export type StructureBlockView = {
  kind: StructureBlockKind;
  level?: number;
  order: number;
  start: number;
  end: number;
  rows?: StructureRowView[];
  latex?: string;
};

export type StructureView = { blocks: StructureBlockView[] };

export const SOURCE_PAGE_CHARS = 16_384;

/** A failure the server named. `code` is stable; `message` is written for the person reading it. */
export class ApiError extends Error {
  readonly code: string;
  /** The HTTP status the failure arrived with; null for a failure that never reached the server. */
  readonly status: number | null;
  /** Structured facts the refusal carries beside its code (an index, an id); null when it carries none. */
  readonly details: Record<string, string> | null;

  constructor(code: string, message: string, status: number | null = null, details: Record<string, string> | null = null) {
    super(message);
    this.name = 'ApiError';
    this.code = code;
    this.status = status;
    this.details = details;
  }
}

const CSRF_HEADER = 'X-InfoScry-Csrf';

let sessionToken: string | null = null;

/** Collections this data directory holds, ordered by name. */
export async function listCollections(): Promise<Collection[]> {
  const body = (await readJson(await fetch('/api/collections'))) as { collections: CollectionResponse[] };
  return body.collections.map(decodeCollection);
}

/** The document statuses the pipeline moves a document through; the server owns this vocabulary. */
export type DocumentStatusName =
  | 'QUEUED'
  | 'COPYING'
  | 'EXTRACTING'
  | 'OCR'
  | 'CHUNKING'
  | 'EMBEDDING'
  | 'INDEXING'
  | 'COMPLETE'
  | 'COMPLETE_WITH_WARNINGS'
  | 'FAILED'
  | 'CANCELLED'
  | 'NEEDS_TOOL';

/** What one unit of a document is; the UI chooses the words a reader actually sees. */
export type UnitKindName = 'PAGE' | 'SECTION' | 'SLIDE' | 'SHEET' | 'LINE' | 'IMAGE';

/**
 * What a document's current attempt has committed.
 *
 * `totalUnits` is null when no extractor announced a total, and the UI must then show a count without a
 * denominator rather than invent one. The two method counters are null when no committed unit carries a
 * stored method, which is what a document extracted before methods were recorded looks like: that is
 * "unknown", not zero.
 */
export type DocumentProgressView = {
  unitKind?: UnitKindName | null;
  totalUnits?: number | null;
  processedUnits: number;
  failedUnits: number;
  directTextUnits?: number | null;
  ocrUnits?: number | null;
};

/**
 * One document row of a collection listing. Safe metadata only: the managed copy's path, the content
 * hash and the stored error message are never part of the wire, so a row cannot carry them further.
 */
export type DocumentApiRow = {
  id: string;
  collectionId: string;
  mediaType: string;
  originalFilename: string;
  sizeBytes: number;
  status: DocumentStatusName;
  createdAt: string;
  updatedAt: string;
  title?: string | null;
  author?: string | null;
  language?: string | null;
  errorCode?: string | null;
  /** The server's own sentence for an image warning the document finished with; fixed wording, never document text. */
  warningNote?: string | null;
  /** Compact progress of the current attempt; absent while the document has no attempt recorded. */
  progress?: DocumentProgressView | null;
  /** OCR text quality, 0-100 (higher is cleaner); absent when unknown. */
  qualityScore?: number;
};

/** A page of one collection's documents plus the total the same criteria match. */
export type DocumentsPage = { documents: DocumentApiRow[]; total: number };

/** One document's collection-scoped detail: its row, its curated error sentence, its first source unit. */
export type DocumentDetail = {
  document: DocumentApiRow;
  /** Who imported the document: whoever started the import that read it in. */
  importedBy?: UserRef | null;
  /** InfoScry's own sentence for the error code; never the stored message, which may quote the document. */
  errorMessage?: string | null;
  /** The first content unit a reader can open, or null when the document has none yet. */
  sourceId?: string | null;
  /** The same counts the row shows, read for this one document. */
  progress?: DocumentProgressView | null;
  /** OCR text quality, 0-100 (higher is cleaner); absent when unknown. */
  qualityScore?: number;
  /**
   * Whether Retry is offered: the document's status has unfinished business, nothing is deleting it, and
   * its managed copy is still there. Admission can still refuse for a reason only it knows, which is why
   * a refusal comes back with its own sentence.
   */
  retryEligible?: boolean;
  /** InfoScry's own sentences for the codes of the units this attempt could not read. */
  warnings?: string[];
};

export type DocumentSort = 'newest' | 'oldest' | 'name-asc' | 'name-desc';

export type DocumentListOptions = {
  /** A literal, case-insensitive contains match on the original filename only. */
  q?: string;
  status?: DocumentStatusName;
  sort?: DocumentSort;
  limit?: number;
  offset?: number;
};

/** One page of a collection's documents, filtered and ordered by the server before it is paged. */
export async function listCollectionDocuments(
  collectionId: string,
  options: DocumentListOptions = {},
): Promise<DocumentsPage> {
  const parameters = new URLSearchParams();
  if (options.q?.trim()) parameters.set('q', options.q.trim());
  if (options.status) parameters.set('status', options.status);
  if (options.sort) parameters.set('sort', options.sort);
  if (options.limit !== undefined) parameters.set('limit', String(options.limit));
  if (options.offset) parameters.set('offset', String(options.offset));
  const collection = encodeURIComponent(collectionId);
  const query = parameters.toString();
  return (await readJson(await fetch(`/api/collections/${collection}/documents${query === '' ? '' : `?${query}`}`))) as DocumentsPage;
}

/** One document's collection-scoped detail. A cross-collection or unknown id is a 404. */
export async function getCollectionDocument(collectionId: string, documentId: string): Promise<DocumentDetail> {
  const collection = encodeURIComponent(collectionId);
  const document = encodeURIComponent(documentId);
  return (await readJson(await fetch(`/api/collections/${collection}/documents/${document}`))) as DocumentDetail;
}

/**
 * One collection's document summary: the whole collection counted by status in one read.
 *
 * `total` and `byStatus` come from the same server-side snapshot, and `byStatus` names every status the
 * server knows — a status with no documents is a zero, never an absence — so a caller can render counts
 * for documents beyond any 50-row page without inventing one.
 */
export type CollectionDocumentSummary = {
  /** Every document in the collection, from the same grouped read as `byStatus`. */
  total: number;
  /** An integer count for every status the server knows, including the ones with no documents. */
  byStatus: Record<DocumentStatusName, number>;
};

/**
 * Read a collection's status counts across the entire collection.
 *
 * The aggregate is deliberately its own request with no listing options: `q` and `status` belong to the
 * page a reader is looking at, and letting them reach this call would report a filtered subset as if it
 * were the collection. An unknown or deleting collection is a 404, like every other collection read.
 */
export async function getCollectionDocumentSummary(collectionId: string): Promise<CollectionDocumentSummary> {
  const collection = encodeURIComponent(collectionId);
  return (await readJson(await fetch(`/api/collections/${collection}/documents/summary`))) as CollectionDocumentSummary;
}

/** Search one collection using the existing search route. */
export async function searchCollection(collection: string, query: string, mode: SearchMode, filters: SearchFilters = {}): Promise<SearchResponse> {
  const parameters = new URLSearchParams({ collection, mode, q: query });
  if (filters.mediaType?.trim()) parameters.append('mediaType', filters.mediaType.trim());
  if (filters.path?.trim()) parameters.set('path', filters.path.trim());
  if (filters.text?.trim()) parameters.set('text', filters.text.trim());
  if (filters.from) parameters.set('from', `${filters.from}T00:00:00.000Z`);
  if (filters.until) parameters.set('until', `${filters.until}T23:59:59.999Z`);
  if (filters.status) parameters.append('status', filters.status);
  if (filters.ocrOnly) parameters.set('ocrOnly', 'true');
  const response = await fetch(`/api/search?${parameters.toString()}`);
  const body = (await readJson(response)) as Partial<SearchResponse> & { hits: SearchHit[]; staleFiltered: number };
  return { ...body, expandedWith: body.expandedWith ?? [], expansionTruncated: body.expansionTruncated ?? false };
}

export async function askDefaultProfile(): Promise<string> {
  const body = (await readJson(await fetch('/api/llm/defaults/ASK'))) as { profileName: string };
  return body.profileName;
}

/** The Ask answers this collection kept, newest first. */
export async function listAsks(collectionId: string): Promise<AskHistoryEntry[]> {
  const collection = encodeURIComponent(collectionId);
  const body = (await readJson(await fetch(`/api/collections/${collection}/asks`))) as { asks: AskHistoryEntry[] };
  return body.asks;
}

export async function listLlmProfilePrices(): Promise<LlmProfilePrice[]> {
  const body = (await readJson(await fetch('/api/llm/profiles'))) as { profiles: LlmProfilePrice[] };
  return body.profiles;
}

/** Full profile list plus the per-role defaults (profile id per role, or null). */
export async function listLlmProfiles(): Promise<LlmProfiles> {
  const body = (await readJson(await fetch('/api/llm/profiles'))) as { profiles: LlmProfile[]; defaults: LlmDefaults };
  return { profiles: body.profiles, defaults: body.defaults };
}

/** The provider configurations the Admin view offers as presets. */
export async function listLlmPresets(): Promise<LlmPreset[]> {
  const body = (await readJson(await fetch('/api/llm/presets'))) as { presets: LlmPreset[] };
  return body.presets;
}

/**
 * One provider's model list, live when reachable and the static fallback otherwise.
 *
 * The route sends this server's API key to the endpoint, so it demands a session credential: the
 * browser presents its CSRF token. After a server restart the cached token is stale; the server
 * answers 401 and the request is retried once with a fresh token, exactly like [mutate].
 */
export async function fetchLlmCatalog(
  provider: LlmProvider,
  endpoint: string,
  apiKeyEnvironmentVariable: string | null,
  imageInputOnly = false,
): Promise<LlmCatalog> {
  const parameters = new URLSearchParams({ provider, endpoint });
  // The server drops a model the catalog states is text-only and keeps one it does not state.
  if (imageInputOnly) parameters.append('imageInput', 'true');
  if (apiKeyEnvironmentVariable !== null) {
    parameters.append('apiKeyEnvironmentVariable', apiKeyEnvironmentVariable);
  }
  const url = `/api/llm/catalog?${parameters.toString()}`;
  const send = async (): Promise<Response> => fetch(url, {
    headers: { [CSRF_HEADER]: await csrfToken() },
  });
  const catalog = (await readJson(await sendWithSessionRetry(send, 'CATALOG_REQUIRES_CREDENTIALS'))) as LlmCatalog;
  // The server leaves an unknown field out, and the form tells "unknown" from "no" by comparing with null.
  return { ...catalog, models: catalog.models.map((model) => ({
    ...model,
    contextWindow: model.contextWindow ?? null,
    maxOutputTokens: model.maxOutputTokens ?? null,
    inputPricePerMillion: model.inputPricePerMillion ?? null,
    outputPricePerMillion: model.outputPricePerMillion ?? null,
    cacheReadPricePerMillion: model.cacheReadPricePerMillion ?? null,
    imageInput: model.imageInput ?? null,
  })) };
}

export async function createLlmProfile(profile: LlmProfileInput): Promise<LlmProfile> {
  const body = (await mutate('/api/llm/profiles', 'POST', profile)) as { profile: LlmProfile };
  return body.profile;
}

export async function updateLlmProfile(id: string, profile: LlmProfileInput): Promise<LlmProfile> {
  const body = (await mutate(`/api/llm/profiles/${encodeURIComponent(id)}`, 'PUT', profile)) as { profile: LlmProfile };
  return body.profile;
}

export async function deleteLlmProfile(id: string): Promise<void> {
  await mutate(`/api/llm/profiles/${encodeURIComponent(id)}`, 'DELETE');
}

/** What one tool-calling check measured, with the saved profile as it now stands. */
export type LlmProfileProbe = {
  profile: LlmProfile;
  textRequestSupported: boolean;
  toolCallingSupported: boolean;
};

/** Measures tool calling for a saved profile: the same two requests as `infoscry llm test`. */
export async function probeLlmProfile(id: string): Promise<LlmProfileProbe> {
  return (await mutate(`/api/llm/profiles/${encodeURIComponent(id)}/probe`, 'POST')) as LlmProfileProbe;
}

/**
 * The server leaves a null field out of its JSON, and the panels tell "no key variable" and "never measured"
 * from a value by comparing with null. An absent field is therefore read as null here, once, where profiles
 * enter the app; otherwise a profile with no key variable would be shown as a missing one.
 */
function normaliseOcrProfile(profile: OcrProfile): OcrProfile {
  return {
    ...profile,
    apiKeyEnvironmentVariable: profile.apiKeyEnvironmentVariable ?? null,
    imageCapabilityMeasured: profile.imageCapabilityMeasured ?? null,
    imageCapabilityCheckedAt: profile.imageCapabilityCheckedAt ?? null,
  };
}

export async function listOcrProfiles(): Promise<OcrProfile[]> {
  const body = (await readJson(await fetch('/api/ocr/profiles'))) as { profiles: OcrProfile[] };
  return body.profiles.map(normaliseOcrProfile);
}

export async function createOcrProfile(profile: OcrProfileInput): Promise<OcrProfile> {
  const body = (await mutate('/api/ocr/profiles', 'POST', profile)) as { profile: OcrProfile };
  return normaliseOcrProfile(body.profile);
}

/**
 * Replaces a profile with its next state. `expectedRevisionId` is the revision the edit was made from: when the
 * profile has moved on the server answers 409 `STALE_OCR_PROFILE_REVISION` and changes nothing. Creating never
 * sends it.
 */
export async function updateOcrProfile(
  id: string,
  profile: OcrProfileInput,
  expectedRevisionId?: string,
): Promise<OcrProfile> {
  const body = (await mutate(
    `/api/ocr/profiles/${encodeURIComponent(id)}`,
    'PATCH',
    expectedRevisionId === undefined ? profile : { ...profile, expectedRevisionId },
  )) as { profile: OcrProfile };
  return normaliseOcrProfile(body.profile);
}

/**
 * One LLM profile as a collection's OCR selects see it. `imageInput` is what the catalog states about the
 * model; null means it does not say. `keyAvailable` is presence only; no key value is ever returned.
 */
export type OcrLlmCandidate = {
  id: string;
  name: string;
  provider: LlmProvider;
  endpoint: string;
  scope: OcrEndpointScope;
  model: string;
  apiKeyEnvironmentVariable: string | null;
  keyAvailable: boolean;
  imageInput: boolean | null;
};

/** The enabled LLM profiles, with what the catalog states about each model's image input. */
export async function listOcrLlmCandidates(): Promise<OcrLlmCandidate[]> {
  const body = (await readJson(await fetch('/api/ocr/llm-profiles'))) as { profiles: OcrLlmCandidate[] };
  return body.profiles.map((candidate) => ({
    ...candidate,
    apiKeyEnvironmentVariable: candidate.apiKeyEnvironmentVariable ?? null,
    imageInput: candidate.imageInput ?? null,
  }));
}

/**
 * Offer an LLM profile for image reading: the server copies it into an OCR profile (or brings its
 * existing copy up to date) and answers with that profile, which is what a collection selects and an attempt
 * pins. A model the catalog states is text-only is refused with 409 `LLM_PROFILE_TEXT_ONLY`.
 */
export async function copyLlmProfileToOcr(llmProfileId: string): Promise<OcrProfile> {
  const body = (await mutate('/api/ocr/profiles/from-llm', 'POST', { llmProfileId })) as { profile: OcrProfile };
  return normaliseOcrProfile(body.profile);
}

/** Retire a profile from new selection; its revisions stay for jobs and history that reference them. */
export async function disableOcrProfile(id: string): Promise<void> {
  await mutate(`/api/ocr/profiles/${encodeURIComponent(id)}`, 'DELETE');
}

/** Check image transport with the server's synthetic image; the route takes no body by design. */
export async function probeOcrProfile(id: string): Promise<OcrProfileProbe> {
  const probe = (await mutate(`/api/ocr/profiles/${encodeURIComponent(id)}/probe`, 'POST')) as OcrProfileProbe;
  return { ...probe, profile: normaliseOcrProfile(probe.profile) };
}

/** Delete one stored conversation (a kept Ask answer or an Investigate conversation) from its collection. */
export async function deleteConversation(collectionId: string, conversationId: string): Promise<void> {
  await mutate(
    `/api/collections/${encodeURIComponent(collectionId)}/conversations/${encodeURIComponent(conversationId)}`,
    'DELETE',
  );
}

export async function setLlmDefault(role: 'ASK' | 'INVESTIGATE', profileId: string): Promise<void> {
  await mutate(`/api/llm/defaults/${role}`, 'PUT', { profileId });
}

/** Start an Ask stream with the browser's session CSRF token. */
export async function startAsk(
  collection: string,
  question: string,
  profile: string,
  signal?: AbortSignal,
  prompt?: string,
): Promise<Response> {
  const send = async (): Promise<Response> => fetch('/api/ask', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', [CSRF_HEADER]: await csrfToken() },
    body: JSON.stringify({ collection, question, profile, ...(prompt === undefined ? {} : { prompt }) }),
    signal,
  });
  return sendWithSessionRetry(send, 'CSRF_TOKEN_INVALID', signal);
}

/** Decode the API's newline-delimited SSE data frames, including frames split across network chunks. */
export async function* readAskEvents(response: Response, signal?: AbortSignal): AsyncGenerator<AskEvent> {
  if (!response.ok) {
    await readJson(response);
  }
  if (response.body === null) throw new ApiError('EMPTY_STREAM', 'the server returned an empty Ask stream');
  const reader = response.body.getReader();
  const cancelReader = (): void => { void reader.cancel().catch(() => undefined); };
  signal?.addEventListener('abort', cancelReader, { once: true });
  const decoder = new TextDecoder();
  let buffer = '';
  try {
    while (true) {
      const { done, value } = await reader.read();
      if (signal?.aborted) break;
      buffer += decoder.decode(value, { stream: !done });
      let boundary = buffer.indexOf('\n\n');
      while (boundary >= 0) {
        const frame = buffer.slice(0, boundary);
        buffer = buffer.slice(boundary + 2);
        const event = parseAskFrame(frame);
        if (event !== null) yield event;
        boundary = buffer.indexOf('\n\n');
      }
      if (done) break;
    }
    if (buffer.trim() !== '') {
      const event = parseAskFrame(buffer);
      if (event !== null) yield event;
    }
  } finally {
    signal?.removeEventListener('abort', cancelReader);
    if (signal?.aborted) await reader.cancel().catch(() => undefined);
    reader.releaseLock();
  }
}

function parseAskFrame(frame: string): AskEvent | null {
  const data = frame.split(/\r?\n/).find((line) => line.startsWith('data:'));
  if (data === undefined) return null;
  try {
    const event = JSON.parse(data.slice(5).trim()) as AskEvent;
    return ['delta', 'usage', 'citation', 'done', 'error'].includes(event.type) ? event : null;
  } catch {
    return null;
  }
}

export async function investigateDefaultProfile(): Promise<string> {
  const body = (await readJson(await fetch('/api/llm/defaults/INVESTIGATE'))) as { profileName: string };
  return body.profileName;
}

export async function listInvestigations(collectionId: string): Promise<InvestigationSummary[]> {
  const collection = encodeURIComponent(collectionId);
  const body = (await readJson(await fetch(`/api/collections/${collection}/investigations`))) as { investigations: InvestigationSummary[] };
  return body.investigations;
}

export async function getInvestigation(collectionId: string, conversationId: string): Promise<InvestigationHistory> {
  const collection = encodeURIComponent(collectionId);
  const id = encodeURIComponent(conversationId);
  const body = (await readJson(await fetch(`/api/collections/${collection}/investigations/${id}`))) as { investigation: InvestigationHistory };
  return body.investigation;
}

/**
 * Start an Investigate turn. `limits` carries the reader's per-question settings; a caller that
 * omits it keeps the server defaults, so `limits` reaches the wire only when it is provided. `prompt`
 * (an id or a name) is sent only when given, so the server applies the collection default otherwise.
 */
export async function startInvestigation(
  collection: string,
  question: string,
  profile: string,
  signal?: AbortSignal,
  limits?: { effortLevel: EffortLevel },
  prompt?: string,
): Promise<Response> {
  return investigateRequest('/api/investigations', {
    collection,
    question,
    profile,
    ...(limits === undefined ? {} : { limits }),
    ...(prompt === undefined ? {} : { prompt }),
  }, signal);
}

/** Continue an existing conversation; the collection and profile are re-validated against its locked snapshot. */
export async function continueInvestigation(
  conversationId: string,
  collection: string,
  question: string,
  profile: string,
  signal?: AbortSignal,
  limits?: { effortLevel: EffortLevel },
): Promise<Response> {
  const path = `/api/investigations/${encodeURIComponent(conversationId)}/continue`;
  return investigateRequest(path, { collection, question, profile, ...(limits === undefined ? {} : { limits }) }, signal);
}

export async function cancelInvestigation(conversationId: string): Promise<void> {
  const response = await fetch(`/api/investigations/${encodeURIComponent(conversationId)}/cancel`, {
    method: 'POST',
    headers: { [CSRF_HEADER]: await csrfToken() },
  });
  await readJson(response);
}

async function investigateRequest(path: string, body: unknown, signal?: AbortSignal): Promise<Response> {
  const send = async (): Promise<Response> => fetch(path, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', [CSRF_HEADER]: await csrfToken() },
    body: JSON.stringify(body),
    signal,
  });
  return sendWithSessionRetry(send, 'CSRF_TOKEN_INVALID', signal);
}

export async function* readInvestigationEvents(response: Response, signal?: AbortSignal): AsyncGenerator<InvestigateEvent> {
  if (!response.ok) await readJson(response);
  if (response.body === null) throw new ApiError('EMPTY_STREAM', 'the server returned an empty Investigate stream');
  const reader = response.body.getReader();
  const cancelReader = (): void => { void reader.cancel().catch(() => undefined); };
  signal?.addEventListener('abort', cancelReader, { once: true });
  const decoder = new TextDecoder();
  let buffer = '';
  try {
    while (true) {
      const { done, value } = await reader.read();
      if (signal?.aborted) break;
      buffer += decoder.decode(value, { stream: !done });
      let boundary = buffer.indexOf('\n\n');
      while (boundary >= 0) {
        const frame = buffer.slice(0, boundary);
        buffer = buffer.slice(boundary + 2);
        const event = parseInvestigationFrame(frame);
        if (event !== null) yield event;
        boundary = buffer.indexOf('\n\n');
      }
      if (done) break;
    }
    if (buffer.trim() !== '') {
      const event = parseInvestigationFrame(buffer);
      if (event !== null) yield event;
    }
  } finally {
    signal?.removeEventListener('abort', cancelReader);
    if (signal?.aborted) await reader.cancel().catch(() => undefined);
    reader.releaseLock();
  }
}

function parseInvestigationFrame(frame: string): InvestigateEvent | null {
  const data = frame.split(/\r?\n/).find((line) => line.startsWith('data:'));
  if (data === undefined || data.slice(5).trim() === '[DONE]') return null;
  try {
    const event = JSON.parse(data.slice(5).trim()) as InvestigateEvent;
    return ['started', 'delta', 'tool', 'usage', 'citation', 'limit', 'answer-start', 'done', 'error'].includes(event.type) ? event : null;
  } catch {
    return null;
  }
}

/**
 * Read one bounded page from the exact source unit represented by a search hit.
 *
 * A citation that names the revision it was read from passes it, so the page comes from that reading
 * rather than from whatever the document publishes now; a caller with no revision to name reads the
 * live unit. The Ask viewer only reaches that case for a citation with no saved excerpt: evidence
 * whose revision is unknown is shown from its own excerpt without any request (the source sheet's
 * revision-unknown label), so a live read can never restate today's text as yesterday's answer.
 */
export async function readSource(
  collectionId: string,
  sourceId: string,
  offset = 0,
  limit = SOURCE_PAGE_CHARS,
  revisionId?: string | null,
): Promise<SourceContentResponse> {
  const collection = encodeURIComponent(collectionId);
  const source = encodeURIComponent(sourceId);
  const revision = revisionId ? `&revision=${encodeURIComponent(revisionId)}` : '';
  const response = await fetch(`/api/collections/${collection}/sources/${source}?offset=${offset}&limit=${limit}${revision}`);
  return (await readJson(response)) as SourceContentResponse;
}

/** A bounded physical page read, pinned to one exact published reading when it has one. */
export type PageReviewOptions = {
  ordinal: number;
  revision?: string;
  offset?: number;
  limit?: number;
};

export type PageReviewResponse = {
  documentId: string;
  unitId: string | null;
  revisionId: string | null;
  ordinal: number;
  documentPages: number | null;
  previousOrdinal: number | null;
  nextOrdinal: number | null;
  text: string;
  offset: number;
  totalChars: number;
  truncated: boolean;
  qualityScore: number | null;
  readingMethod: string | null;
  imageKind: 'ocr' | 'original' | 'none';
  /** True when the page's structure could not be kept and the page was reduced to paragraphs. */
  structureDegraded: boolean;
  /** The structure over this served slice, absent when the page has none or it does not verify. */
  structure?: StructureView;
};

export async function getDocumentPageReview(
  collectionId: string,
  documentId: string,
  options: PageReviewOptions,
): Promise<PageReviewResponse> {
  const params = new URLSearchParams({ ordinal: String(options.ordinal) });
  if (options.revision !== undefined) params.set('revision', options.revision);
  if (options.offset !== undefined) params.set('offset', String(options.offset));
  if (options.limit !== undefined) params.set('limit', String(options.limit));
  const response = await fetch(`${pageReviewPath(collectionId, documentId)}?${params}`);
  return (await readJson(response)) as PageReviewResponse;
}

/** Build the image request from the metadata's exact document/revision/page/kind tuple. */
export function documentPageReviewImageUrl(
  collectionId: string,
  page: Pick<PageReviewResponse, 'documentId' | 'revisionId' | 'ordinal' | 'imageKind'>,
): string | null {
  if (page.imageKind === 'none') return null;
  const params = new URLSearchParams({ ordinal: String(page.ordinal), kind: page.imageKind });
  if (page.revisionId !== null) params.set('revision', page.revisionId);
  return `${pageReviewPath(collectionId, page.documentId)}/image?${params}`;
}

function pageReviewPath(collectionId: string, documentId: string): string {
  return `/api/collections/${encodeURIComponent(collectionId)}/documents/${encodeURIComponent(documentId)}/page-review`;
}

// ---- images of one document's reading ----

/** Where an image sits: an image of a page or file (`parent`), its one-based index there, and a normalised box when it is a region of a page. */
export type ImageRegionLocator = {
  type: 'image_region';
  parent: { type?: string; page?: number; name?: string; [key: string]: unknown };
  index: number;
  box: { left: number; top: number; right: number; bottom: number } | null;
};

export type ImageView = {
  unitId: string;
  locator: ImageRegionLocator;
  /** The locator's own description, such as `image 2 on page 14`. */
  label: string;
  parentUnitId: string;
  kind: string;
  mediaType: string;
  widthPx: number;
  heightPx: number;
  caption: string | null;
  captionSource: string | null;
};

function imagesPath(collectionId: string, documentId: string): string {
  return `/api/collections/${encodeURIComponent(collectionId)}/documents/${encodeURIComponent(documentId)}/images`;
}

/** The images of a document's published (or the given) revision, in reading order. */
export async function listImages(collectionId: string, documentId: string, revisionId?: string | null): Promise<ImageView[]> {
  const query = revisionId ? `?revision=${encodeURIComponent(revisionId)}` : '';
  return (await readJson(await fetch(`${imagesPath(collectionId, documentId)}${query}`))) as ImageView[];
}

/** The query that names a revision, so an older reading shows its own pictures and not the current reading's. */
function revisionQuery(revisionId?: string | null): string {
  return revisionId ? `?revision=${encodeURIComponent(revisionId)}` : '';
}

export function imageFileUrl(collectionId: string, documentId: string, unitId: string, revisionId?: string | null): string {
  return `${imagesPath(collectionId, documentId)}/${encodeURIComponent(unitId)}/file${revisionQuery(revisionId)}`;
}

export function imageThumbnailUrl(collectionId: string, documentId: string, unitId: string, revisionId?: string | null): string {
  return `${imagesPath(collectionId, documentId)}/${encodeURIComponent(unitId)}/thumbnail${revisionQuery(revisionId)}`;
}

/** The text a reader sees for an image: its caption, else the locator's own description with a capital. */
export function imageAltText(image: ImageView): string {
  const caption = image.caption?.trim();
  if (caption) return caption;
  const label = image.label.trim();
  return label === '' ? `Image ${image.locator.index}` : label.charAt(0).toUpperCase() + label.slice(1);
}

/** The page an image came from, for "from page 14"; null when its parent is not a page. */
export function imageParentPage(image: ImageView): number | null {
  const page = image.locator.parent.page;
  return typeof page === 'number' ? page : null;
}

/** True for a locator that names an image of a document rather than a page or text. */
export function isImageRegionLocator(locator: unknown): locator is ImageRegionLocator {
  return typeof locator === 'object' && locator !== null && (locator as { type?: unknown }).type === 'image_region';
}

// ---- selectable PDF copies of one published revision ----

/** The state of one revision's selectable PDF copy. NOT_CREATED means no artifact exists yet. */
export type PdfArtifactState = 'NOT_CREATED' | 'QUEUED' | 'BUILDING' | 'READY' | 'PARTIAL' | 'FAILED';

/** How one physical page of the copy was written. UNAVAILABLE pages carry a reason; the others do not. */
export type PdfPageCoverage = 'NATIVE' | 'OCR' | 'BLANK' | 'UNAVAILABLE';

export type PdfPageResult = {
  ordinal: number;
  coverage: PdfPageCoverage;
  reasonCode: string | null;
};

/**
 * One revision's selectable PDF status. `key` names the attempt, `totalPages` is null until measured,
 * and `reasonCode` is a safe code, never a message. The server writes the nullable fields as explicit
 * nulls; the decoder also reads an omitted field as null so the UI never renders `undefined`.
 */
export type PdfArtifactStatus = {
  revisionId: string;
  key: string | null;
  state: PdfArtifactState;
  selectablePages: number;
  totalPages: number | null;
  blankPages: number;
  unavailablePages: PdfPageResult[];
  reasonCode: string | null;
};

export type CreateSelectablePdfRequest = { revisionId: string; retry: boolean };

const PDF_ARTIFACT_STATES: readonly PdfArtifactState[] = ['NOT_CREATED', 'QUEUED', 'BUILDING', 'READY', 'PARTIAL', 'FAILED'];
const PDF_PAGE_COVERAGES: readonly PdfPageCoverage[] = ['NATIVE', 'OCR', 'BLANK', 'UNAVAILABLE'];

function selectablePdfPath(collectionId: string, documentId: string): string {
  return `/api/collections/${encodeURIComponent(collectionId)}/documents/${encodeURIComponent(documentId)}/selectable-pdf`;
}

/**
 * Read one revision's status. A GET only: it never generates, enqueues or calls a provider, so opening a
 * source may call it freely.
 */
export async function getSelectablePdfStatus(
  collectionId: string,
  documentId: string,
  revisionId: string,
): Promise<PdfArtifactStatus> {
  const response = await fetch(`${selectablePdfPath(collectionId, documentId)}?revision=${encodeURIComponent(revisionId)}`);
  return decodePdfArtifactStatus(await readJson(response));
}

/**
 * Create the copy for a revision, or retry an unsuccessful one. The server returns the current identity, so
 * a repeated call returns what the first one started. `retry` is always sent explicitly.
 */
export async function createSelectablePdf(
  collectionId: string,
  documentId: string,
  request: CreateSelectablePdfRequest,
): Promise<PdfArtifactStatus> {
  const body = await mutate(selectablePdfPath(collectionId, documentId), 'POST', {
    revisionId: request.revisionId,
    retry: request.retry === true,
  });
  return decodePdfArtifactStatus(body);
}

/**
 * The relative URL of a verified copy. `inline` opens it in the browser's viewer; otherwise the browser
 * downloads it. Opening or downloading performs no generation.
 */
export function selectablePdfFileHref(
  collectionId: string,
  documentId: string,
  revisionId: string,
  key: string,
  inline: boolean,
): string {
  return `${selectablePdfPath(collectionId, documentId)}/file?revision=${encodeURIComponent(revisionId)}&key=${encodeURIComponent(key)}&inline=${inline ? 'true' : 'false'}`;
}

function decodePdfArtifactStatus(value: unknown): PdfArtifactStatus {
  const raw = (value ?? {}) as Record<string, unknown>;
  const state = raw.state;
  if (typeof raw.revisionId !== 'string' || !PDF_ARTIFACT_STATES.includes(state as PdfArtifactState)) {
    throw new ApiError('INVALID_RESPONSE', 'the server answered with a selectable PDF status this page cannot read');
  }
  const key = typeof raw.key === 'string' ? raw.key : null;
  // A queued, building, ready or partial artifact always names its attempt; NOT_CREATED and FAILED may not.
  if (key === null && ['QUEUED', 'BUILDING', 'READY', 'PARTIAL'].includes(state as string)) {
    throw new ApiError('INVALID_RESPONSE', 'the server answered with a selectable PDF without its attempt key');
  }
  const unavailable = Array.isArray(raw.unavailablePages) ? raw.unavailablePages : [];
  return {
    revisionId: raw.revisionId,
    key,
    state: state as PdfArtifactState,
    selectablePages: typeof raw.selectablePages === 'number' ? raw.selectablePages : 0,
    totalPages: typeof raw.totalPages === 'number' ? raw.totalPages : null,
    blankPages: typeof raw.blankPages === 'number' ? raw.blankPages : 0,
    unavailablePages: unavailable.map(decodePdfPageResult),
    reasonCode: typeof raw.reasonCode === 'string' ? raw.reasonCode : null,
  };
}

function decodePdfPageResult(value: unknown): PdfPageResult {
  const raw = (value ?? {}) as Record<string, unknown>;
  if (typeof raw.ordinal !== 'number' || !PDF_PAGE_COVERAGES.includes(raw.coverage as PdfPageCoverage)) {
    throw new ApiError('INVALID_RESPONSE', 'the server answered with a selectable PDF page this page cannot read');
  }
  return {
    ordinal: raw.ordinal,
    coverage: raw.coverage as PdfPageCoverage,
    reasonCode: typeof raw.reasonCode === 'string' ? raw.reasonCode : null,
  };
}

/**
 * The extensions an import keeps. `include` keeps only those extensions; `exclude` keeps everything else.
 * Both empty means every file. The server refuses a request that gives both.
 */
export interface ExtensionFilterRequest {
  include: string[];
  exclude: string[];
}

export type ReadingMethodOption = {
  method: string;
  label: string;
  destination: string;
  available: boolean;
  unavailableReason: string | null;
  external: boolean;
};
export type ReadingMethodList = { methods: ReadingMethodOption[]; default: string | null };
/** A folder below one of the server's import folders: the root's id and the path below it. */
export type ServerFolderRef = { root: string; path: string };
export type ImportPreviewRequest = {
  collection: string;
  /** Files uploaded to the collection from this computer, by upload id; empty when a server folder is read. */
  uploads: string[];
  /** A folder the server's administrator made available, read in place of uploads. */
  serverFolder?: ServerFolderRef;
  /** Whether a server folder's subfolders are read too. */
  recursive?: boolean;
  include: string[];
  exclude: string[];
  method: string;
};
export type ImportPreview = {
  /** `pages` is what will be read; `documentPages` is every page the file has, when it could be counted. */
  files: { path: string; pages: number | null; reason: string | null; documentPages?: number | null }[];
  totalPages: number;
  atLeast: boolean;
  destination: string;
  external: boolean;
  estimatedCostUsd: number | null;
  costBasis: string | null;
  previewHash: string;
};
export type ImportStarted = { accepted?: boolean; job: JobApiView };

/** A rescan's list also offers *Keep current text* (`keep`); an import's never does. */
export async function listReadingMethods(collectionId: string, purpose?: 'rescan'): Promise<ReadingMethodList> {
  const collection = encodeURIComponent(collectionId);
  const query = purpose === 'rescan' ? '?for=rescan' : '';
  return (await readJson(await fetch(`/api/collections/${collection}/reading-methods${query}`))) as ReadingMethodList;
}

/** An uploaded file: its upload id to import, or the document its bytes already are in the collection. */
export type Upload = { uploadId?: string | null; name: string; sizeBytes: number; sha256: string; existingDocumentId?: string | null };

/** Uploads one file to a collection for import, as the raw body of one request. */
export async function uploadFile(collectionId: string, file: File): Promise<Upload> {
  const send = async (): Promise<Response> => fetch(`/api/collections/${encodeURIComponent(collectionId)}/uploads`, {
    method: 'POST',
    headers: {
      'Content-Type': 'application/octet-stream',
      'X-InfoScry-Filename': encodeURIComponent(file.name),
      [CSRF_HEADER]: await csrfToken(),
    },
    body: file,
  });
  return (await readJson(await sendWithSessionRetry(send, 'CSRF_TOKEN_INVALID'))) as Upload;
}

/** One server folder as an importer browses it; `roots` is empty when the server offers none. */
export type ServerFolders = {
  roots: { id: string; name: string }[];
  root?: string | null;
  path: string;
  folders: { name: string; path: string }[];
  files: number;
};

/** Lists a server folder an editor may import; without [root], the first root's top folder. */
export async function listServerFolders(collectionId: string, root?: string, path?: string): Promise<ServerFolders> {
  const query = new URLSearchParams();
  if (root !== undefined) query.set('root', root);
  if (path !== undefined && path !== '') query.set('path', path);
  const suffix = query.size > 0 ? `?${query}` : '';
  return (await readJson(await fetch(`/api/collections/${encodeURIComponent(collectionId)}/server-folders${suffix}`))) as ServerFolders;
}

export async function previewImport(request: ImportPreviewRequest): Promise<ImportPreview> {
  return (await mutate('/api/imports/preview', 'POST', request)) as ImportPreview;
}

export async function startImport(
  request: ImportPreviewRequest & { previewHash: string; requestId: string; imageExtraction?: ImageExtraction; entityExtraction?: EntityChoice },
): Promise<ImportStarted> {
  return (await mutate('/api/imports', 'POST', request)) as ImportStarted;
}

/** One job's current record; polling stops once `state` is terminal. */
export async function getJob(id: string): Promise<JobApiView> {
  const body = (await readJson(await fetch(`/api/jobs/${encodeURIComponent(id)}`))) as { job: JobApiView };
  return body.job;
}

/** The jobs that have not ended, queued or running, oldest first: the one being worked on comes first. */
export async function listActiveJobs(): Promise<JobApiView[]> {
  const body = (await readJson(await fetch('/api/jobs?active=true&limit=200'))) as { jobs: JobApiView[] };
  return body.jobs;
}

/**
 * Cancels a job. A queued job ends at once, a running one at its next stage boundary, and an import paused
 * when a job is running; a job that already ended is answered unchanged.
 */
export async function cancelJob(id: string): Promise<JobApiView> {
  const body = (await mutate(`/api/jobs/${encodeURIComponent(id)}/cancel`, 'POST')) as { job: JobApiView };
  return body.job;
}

/** A page of one import's files plus how many files the import has in all. */
export type ImportItemsPage = { items: ImportItemApiView[]; total: number };

/** One page of the per-file results an import finished with, in the order the import worked through them. */
export async function getImportItems(
  id: string,
  page: { limit: number; offset: number },
): Promise<ImportItemsPage> {
  const query = new URLSearchParams({ limit: String(page.limit), offset: String(page.offset) });
  return (await readJson(await fetch(`/api/jobs/${encodeURIComponent(id)}/items?${query}`))) as ImportItemsPage;
}

/**
 * One import of a collection as its history lists it: the job's durable state and stage, how many of its
 * files it has finished, and where its per-file outcomes are read.
 *
 * The counters are files, one per selected source; an import queues files, never OCR pages. The route
 * carries no source path, no worker payload, and no stored failure text.
 */
export type ImportHistoryEntry = {
  id: string;
  state: JobState;
  stage?: string | null;
  /** The file the import is working on now, as its own name; never the path it was selected from. */
  currentItem?: string | null;
  /** Committed units of the currently read document, separate from file counts. */
  currentProgress?: DocumentProgressView | null;
  filesCompleted: number;
  filesTotal: number;
  errorCode?: string | null;
  createdAt: string;
  updatedAt: string;
  /** The persisted per-file outcomes of this import, on the existing job-items route. */
  itemsUrl: string;
};

/** A page of one collection's imports plus the total the same criteria match. */
export type ImportHistoryPage = { imports: ImportHistoryEntry[]; total: number };

/** One page of a collection's durable import history, newest first. */
export async function listCollectionImports(
  collectionId: string,
  options: { limit?: number; offset?: number } = {},
): Promise<ImportHistoryPage> {
  const parameters = new URLSearchParams();
  if (options.limit !== undefined) parameters.set('limit', String(options.limit));
  if (options.offset) parameters.set('offset', String(options.offset));
  const collection = encodeURIComponent(collectionId);
  const query = parameters.toString();
  return (await readJson(
    await fetch(`/api/collections/${collection}/imports${query === '' ? '' : `?${query}`}`),
  )) as ImportHistoryPage;
}

/** Creates a collection, or throws [ApiError] with the server's reason. */
export async function createCollection(name: string, description?: string): Promise<Collection> {
  const request: { name: string; description?: string } = { name };
  if (description !== undefined && description.trim() !== '') {
    request.description = description;
  }
  const response = await fetch('/api/collections', {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      [CSRF_HEADER]: await csrfToken(),
    },
    body: JSON.stringify(request),
  });
  const body = (await readJson(response)) as { collection: CollectionResponse };
  return decodeCollection(body.collection);
}

/** Renames a collection. Its id, its documents and its import history stay as they were. */
export async function renameCollection(collectionId: string, name: string, version?: number): Promise<Collection> {
  const body = (await mutate(`/api/collections/${encodeURIComponent(collectionId)}`, 'PATCH', { name }, version)) as {
    collection: CollectionResponse;
  };
  return decodeCollection(body.collection);
}

/**
 * Saves the OCR languages a collection snapshots into future imports and explicit retries. Nothing is
 * reprocessed by this call: documents that completed are left alone.
 */
/** A collection's ignore patterns: files and folders that no import into it attempts. One entry per line. */
export async function getCollectionIgnorePatterns(collectionId: string): Promise<string[]> {
  const body = (await readJson(
    await fetch(`/api/collections/${encodeURIComponent(collectionId)}/ignore-patterns`),
  )) as { patterns: string[] };
  return body.patterns;
}

/**
 * Replaces a collection's ignore patterns. The server validates every line and refuses an invalid one with
 * `INVALID_REQUEST`; it answers with the list as saved (trimmed, blank lines dropped).
 */
export async function updateCollectionIgnorePatterns(collectionId: string, patterns: string[], version?: number): Promise<string[]> {
  const body = (await mutate(
    `/api/collections/${encodeURIComponent(collectionId)}/ignore-patterns`,
    'PUT',
    { patterns },
    version,
  )) as { patterns: string[] };
  return body.patterns;
}

/** Which of Ask and Investigate a prompt is written for. */
export type PromptRole = 'ASK' | 'INVESTIGATE';

/** One prompt a collection can use. Default is `id: "default"`, `builtIn: true`, and is never stored. */
export type CollectionPrompt = {
  id: string;
  name: string;
  body: string;
  version: number;
  builtIn: boolean;
  /** Who wrote the current version; absent for the shipped Default. */
  updatedBy?: UserRef | null;
};

/** The prompts for one role, Default first, and the id of the one new conversations start with. */
export type RolePrompts = { defaultId: string; prompts: CollectionPrompt[] };

/** Every prompt a collection can use, plus the core rules that always come first. */
export type CollectionPrompts = { coreRules: string; ask: RolePrompts; investigate: RolePrompts };

const promptsPath = (collectionId: string): string => `/api/collections/${encodeURIComponent(collectionId)}/prompts`;

/** The collection's prompts for Ask and Investigate, Default first in each role. */
export async function getCollectionPrompts(collectionId: string): Promise<CollectionPrompts> {
  return (await readJson(await fetch(promptsPath(collectionId)))) as CollectionPrompts;
}

/**
 * Stores a new prompt. The server answers 201 when it was stored and 200 when an identical prompt
 * already existed, so the caller gets the stored prompt either way; a different prompt with the same
 * name is refused with `PROMPT_NAME_TAKEN`.
 */
export async function createCollectionPrompt(
  collectionId: string,
  role: PromptRole,
  name: string,
  body: string,
): Promise<CollectionPrompt> {
  return (await mutate(promptsPath(collectionId), 'POST', { role, name, body })) as CollectionPrompt;
}

/** Renames or rewrites a stored prompt. The version moves only when the body changes. */
export async function updateCollectionPrompt(
  collectionId: string,
  promptId: string,
  name: string,
  body: string,
  version?: number,
): Promise<CollectionPrompt> {
  return (await mutate(`${promptsPath(collectionId)}/${encodeURIComponent(promptId)}`, 'PUT', { name, body }, version)) as CollectionPrompt;
}

/** Removes a stored prompt; a prompt already gone is not an error. */
export async function deleteCollectionPrompt(collectionId: string, promptId: string): Promise<void> {
  await mutate(`${promptsPath(collectionId)}/${encodeURIComponent(promptId)}`, 'DELETE');
}

// ---- collection corrections ----

/** A standing correction of a collection, with how many places it changed in published text. */
export type CorrectionRule = {
  id: string;
  find: string;
  replace: string;
  exactCase: boolean;
  matches: number;
  /** The rule's version, sent back with an edit. */
  version?: number;
  /** Who last changed the rule, and when. */
  updatedBy?: UserRef | null;
  updatedAt?: string | null;
};

/** A rule as the reader writes it. */
export type CorrectionRuleInput = { find: string; replace: string; exactCase: boolean };

/** A collection's rules and its correction job (running, or the last one; null when none ever ran). */
export type CorrectionList = { rules: CorrectionRule[]; job: JobApiView | null };

/** One place a rule matches: the text as it reads now and as it would read. */
export type CorrectionExample = { documentId: string; sourceId: string; before: string; after: string };

export type CorrectionPreview = { matches: number; documents: number; examples: CorrectionExample[] };

const correctionsPath = (collectionId: string): string => `/api/collections/${encodeURIComponent(collectionId)}/corrections`;

/** The collection's corrections and its correction job. */
export async function getCorrections(collectionId: string): Promise<CorrectionList> {
  const body = (await readJson(await fetch(correctionsPath(collectionId)))) as { rules: CorrectionRule[]; job?: JobApiView | null };
  return { rules: body.rules ?? [], job: body.job ?? null };
}

/** Stores rule [ruleId] and starts the collection's correction job; repeating it stores nothing new. */
export async function putCorrection(collectionId: string, ruleId: string, rule: CorrectionRuleInput, version?: number): Promise<CorrectionRule> {
  return (await mutate(`${correctionsPath(collectionId)}/${encodeURIComponent(ruleId)}`, 'PUT', rule, version)) as CorrectionRule;
}

/** Removes a rule; one already gone is not an error. */
export async function deleteCorrection(collectionId: string, ruleId: string): Promise<void> {
  await mutate(`${correctionsPath(collectionId)}/${encodeURIComponent(ruleId)}`, 'DELETE');
}

/** What [rule] would change (replacing [replacingId] when it edits one); stores nothing. */
export async function previewCorrection(
  collectionId: string,
  rule: CorrectionRuleInput,
  replacingId?: string | null,
): Promise<CorrectionPreview> {
  const body = replacingId ? { ...rule, replacingId } : rule;
  return (await mutate(`${correctionsPath(collectionId)}/preview`, 'POST', body)) as CorrectionPreview;
}

/** What removing rule [ruleId] would change: the documents whose text returns to the reading. */
export async function previewCorrectionRemoval(collectionId: string, ruleId: string): Promise<CorrectionPreview> {
  return (await mutate(`${correctionsPath(collectionId)}/preview`, 'POST', { removingId: ruleId })) as CorrectionPreview;
}

/** Starts the collection's correction job again (Retry), or answers with the one already running. */
export async function applyCorrections(collectionId: string): Promise<JobApiView> {
  return ((await mutate(`${correctionsPath(collectionId)}/apply`, 'POST')) as { job: JobApiView }).job;
}

// ---- collection image rescan ----

/** Which documents finding images again would cover, why the others are left out, and the job doing it. */
/** How one collection-wide image rescan is getting on, counted over the per-document rescans it started. */
export type ImageRescanRun = {
  jobId: string;
  documents: number;
  examined: number;
  started: number;
  done: number;
  failed: number;
  cancelled: number;
  scanning: number;
  waiting: number;
  currentDocument?: string | null;
  /** True while documents are still being started or scanned. */
  active: boolean;
  cancelRequested: boolean;
  /** Why the run failed when no document could be started. */
  errorCode?: string | null;
};

export type ImageRescanCensus = {
  eligible: number;
  /** Left-out documents by reason: UNSUPPORTED_FORMAT, NOT_READ, DELETING. */
  skipped: Record<string, number>;
  job: JobApiView | null;
  run?: ImageRescanRun | null;
};

const imageRescanPath = (collectionId: string): string =>
  `/api/collections/${encodeURIComponent(collectionId)}/image-rescan`;

export async function getImageRescanCensus(collectionId: string): Promise<ImageRescanCensus> {
  const body = (await readJson(await fetch(imageRescanPath(collectionId)))) as Partial<ImageRescanCensus>;
  return { eligible: body.eligible ?? 0, skipped: body.skipped ?? {}, job: body.job ?? null, run: body.run ?? null };
}

/** The collection's latest image rescan run, or null when it never had one. */
export async function getImageRescanRun(collectionId: string): Promise<ImageRescanRun | null> {
  const body = (await readJson(await fetch(`${imageRescanPath(collectionId)}/run`))) as { run?: ImageRescanRun | null };
  return body.run ?? null;
}

/** Stops the collection's image rescan run and every rescan it started that has not ended. */
export async function cancelImageRescan(collectionId: string): Promise<ImageRescanRun | null> {
  return ((await mutate(`${imageRescanPath(collectionId)}/cancel`, 'POST')) as { run?: ImageRescanRun | null }).run ?? null;
}

/** Starts finding the images of every document, keeping their text; answers the collection's running job if any. */
export async function startImageRescan(
  collectionId: string,
  imageExtraction: Exclude<ImageExtraction, 'off'>,
): Promise<JobApiView> {
  return ((await mutate(imageRescanPath(collectionId), 'POST', { imageExtraction })) as { job: JobApiView }).job;
}

// ---- people, places and events ----

export type EntityType = string;
export type OntologyProperty = { name: string; kind: 'TEXT' | 'NUMBER' | 'DATE' | 'CHOICE'; unit?: string; options?: string[] };
export type OntologyType = { name: string; description: string; properties: OntologyProperty[] };
export type EntityOntology = { version: number; types: OntologyType[] };
export type ClaimStatus = 'UNREVIEWED' | 'CONFIRMED' | 'CORRECTED' | 'REJECTED' | 'OUTDATED';

export type EntityListRow = { id: string; type: EntityType; displayName: string; mentions: number; documents: number; toReview: number };
export type EntityPage = { rows: EntityListRow[]; total: number };

/** One line of an entity page or review list: a mention or a relation, with its source and review state. */
export type EntityLine = {
  kind: 'MENTION' | 'RELATION';
  claimId: string;
  version: number;
  documentId: string;
  documentTitle: string;
  unitId: string;
  locatorLabel: string;
  excerpt: string;
  status: ClaimStatus;
  /** The unit's text changed since the claim was extracted; [revisionId] names the text it came from. */
  textChanged: boolean;
  revisionId?: string | null;
  label?: string | null;
  otherEntityId?: string | null;
  otherName?: string | null;
  timeText?: string | null;
  dateFrom?: string | null;
  dateTo?: string | null;
  clockFrom?: string | null;
  properties?: { name: string; kind: string; unit?: string | null; value: string }[];
};

export type EntityConnection = { entityId: string; name: string; labels: string[]; sources: number };
export type CoOccurrence = { entityId: string; name: string; units: number };
export type DocumentMentions = { documentId: string; documentTitle: string; lines: EntityLine[] };

export type EntityProfile = {
  id: string;
  type: EntityType;
  displayName: string;
  version: number;
  names: string[];
  mentionCount: number;
  documentCount: number;
  toReview: number;
  timeline: EntityLine[];
  connections: EntityConnection[];
  coOccurring: CoOccurrence[];
  mentions: DocumentMentions[];
};

export type ProposalLine = {
  entityA: string;
  nameA: string;
  documentsA: number;
  entityB: string;
  nameB: string;
  documentsB: number;
  version: number;
};
export type NameProposals = { type: EntityType; matchKey: string; name: string; proposals: ProposalLine[] };
export type OutdatedClaim = { claim: EntityLine; newClaims: EntityLine[] };
export type EntityReviewQueue = { names: NameProposals[]; outdated: OutdatedClaim[] };

export type EntityRun = {
  jobId: string;
  total: number;
  done: number;
  active: boolean;
  cancelRequested: boolean;
  summary?: string | null;
  errorCode?: string | null;
};

export type EntityCensus = {
  toRead: number;
  current: number;
  /** Units left out, by reason: BUSY (being read now) or FAILED_TWICE. */
  skipped: Record<string, number>;
  estimatedCostUsd?: number | null;
  job: JobApiView | null;
  /** Current units whose reading used earlier type definitions; only Extract again applies the current ones. */
  earlierDefinitions?: number;
};

export type EntitySettings = { defaultProfileId: string | null; version: number };

/** Extraction approved in an import or rescan start dialog; started once that work has finished. */
export type EntityChoice = { profileId: string; approvedUnits: number };

export type ClaimDecision = 'confirm' | 'reject' | 'correct';

const entitiesPath = (collectionId: string): string => `/api/collections/${encodeURIComponent(collectionId)}/entities`;

export async function getEntityOntology(collectionId: string): Promise<EntityOntology> {
  return (await readJson(await fetch(`${entitiesPath(collectionId)}/ontology`))) as EntityOntology;
}

export async function putEntityOntology(collectionId: string, ontology: EntityOntology): Promise<EntityOntology> {
  return (await mutate(`${entitiesPath(collectionId)}/ontology`, 'PUT', ontology)) as EntityOntology;
}

export async function listEntities(
  collectionId: string,
  filter: { type?: EntityType | null; name?: string; reviewedOnly?: boolean; offset?: number; limit?: number } = {},
): Promise<EntityPage> {
  const query = new URLSearchParams();
  if (filter.type) query.set('type', filter.type);
  if (filter.name && filter.name.trim().length > 0) query.set('name', filter.name.trim());
  if (filter.reviewedOnly) query.set('reviewedOnly', 'true');
  if (filter.offset !== undefined) query.set('offset', String(filter.offset));
  if (filter.limit !== undefined) query.set('limit', String(filter.limit));
  const suffix = query.size > 0 ? `?${query}` : '';
  const body = (await readJson(await fetch(`${entitiesPath(collectionId)}${suffix}`))) as Partial<EntityPage>;
  return { rows: body.rows ?? [], total: body.total ?? 0 };
}

/** The entity an id names now (a merged id answers the entity it was merged into). */
export async function getEntity(collectionId: string, entityId: string, reviewedOnly = false): Promise<EntityProfile> {
  const suffix = reviewedOnly ? '?reviewedOnly=true' : '';
  return (await readJson(await fetch(`${entitiesPath(collectionId)}/${encodeURIComponent(entityId)}${suffix}`))) as EntityProfile;
}

export async function getEntityReview(collectionId: string): Promise<EntityReviewQueue> {
  const body = (await readJson(await fetch(`${entitiesPath(collectionId)}/review`))) as Partial<EntityReviewQueue>;
  return { names: body.names ?? [], outdated: body.outdated ?? [] };
}

export async function getEntityCensus(collectionId: string, profileId: string | null, again: boolean): Promise<EntityCensus> {
  const query = new URLSearchParams();
  if (profileId) query.set('profileId', profileId);
  if (again) query.set('again', 'true');
  const suffix = query.size > 0 ? `?${query}` : '';
  const body = (await readJson(await fetch(`${entitiesPath(collectionId)}/extraction${suffix}`))) as Partial<EntityCensus>;
  return {
    toRead: body.toRead ?? 0,
    current: body.current ?? 0,
    skipped: body.skipped ?? {},
    estimatedCostUsd: body.estimatedCostUsd ?? null,
    job: body.job ?? null,
  };
}

/** Starts extraction capped at the approved units; answers the collection's running job when it covers this one. */
export async function startEntityExtraction(collectionId: string, profileId: string, again: boolean, approvedUnits: number): Promise<JobApiView> {
  return ((await mutate(`${entitiesPath(collectionId)}/extraction`, 'POST', { profileId, again, approvedUnits })) as { job: JobApiView }).job;
}

export async function getEntityRun(collectionId: string): Promise<EntityRun | null> {
  const body = (await readJson(await fetch(`${entitiesPath(collectionId)}/extraction/run`))) as { run?: EntityRun | null };
  return body.run ?? null;
}

export async function cancelEntityExtraction(collectionId: string): Promise<EntityRun | null> {
  return ((await mutate(`${entitiesPath(collectionId)}/extraction/cancel`, 'POST')) as { run?: EntityRun | null }).run ?? null;
}

export async function getEntitySettings(collectionId: string): Promise<EntitySettings> {
  const body = (await readJson(await fetch(`${entitiesPath(collectionId)}/settings`))) as Partial<EntitySettings>;
  return { defaultProfileId: body.defaultProfileId ?? null, version: body.version ?? 0 };
}

export async function setEntitySettings(collectionId: string, defaultProfileId: string | null, version: number): Promise<EntitySettings> {
  const body = (await mutate(`${entitiesPath(collectionId)}/settings`, 'PUT', { defaultProfileId, version })) as Partial<EntitySettings>;
  return { defaultProfileId: body.defaultProfileId ?? null, version: body.version ?? version };
}

/** Confirms, rejects or corrects one claim, made against the version the row showed. */
export async function reviewClaim(
  collectionId: string,
  line: Pick<EntityLine, 'kind' | 'claimId' | 'version'>,
  decision: ClaimDecision,
  fields?: Record<string, string | null>,
): Promise<void> {
  const kind = line.kind === 'RELATION' ? 'relations' : 'mentions';
  await mutate(`${entitiesPath(collectionId)}/${kind}/${encodeURIComponent(line.claimId)}/review`, 'POST', {
    version: line.version,
    decision,
    ...(fields === undefined ? {} : { fields }),
  });
}

export async function decideEntityProposal(collectionId: string, proposal: ProposalLine, accept: boolean): Promise<void> {
  await mutate(`${entitiesPath(collectionId)}/proposals/review`, 'POST', {
    entityA: proposal.entityA,
    entityB: proposal.entityB,
    version: proposal.version,
    accept,
  });
}

/** Accepts every pending same-name proposal for one name; answers how many merges it made. */
export async function acceptEntityName(collectionId: string, type: EntityType, matchKey: string): Promise<number> {
  return ((await mutate(`${entitiesPath(collectionId)}/proposals/accept-name`, 'POST', { type, matchKey })) as { merged: number }).merged;
}

export async function keepOutdatedClaim(collectionId: string, line: Pick<EntityLine, 'claimId' | 'version'>): Promise<void> {
  await mutate(`${entitiesPath(collectionId)}/outdated/${encodeURIComponent(line.claimId)}/keep`, 'POST', { version: line.version });
}

export async function discardOutdatedClaim(collectionId: string, line: Pick<EntityLine, 'claimId' | 'version'>): Promise<void> {
  await mutate(`${entitiesPath(collectionId)}/outdated/${encodeURIComponent(line.claimId)}/discard`, 'POST', { version: line.version });
}

/** Moves mentions out of an entity into a new one; answers the new entity's id. */
export async function splitEntity(collectionId: string, entityId: string, mentionIds: string[], version: number): Promise<string> {
  const path = `${entitiesPath(collectionId)}/${encodeURIComponent(entityId)}/split`;
  return ((await mutate(path, 'POST', { mentionIds, version })) as { entityId: string }).entityId;
}

// ---- collection glossary ----

/** One name of a glossary group; a prefix term also matches words that start with it. */
export type GlossaryTerm = { text: string; prefix: boolean };

/** Names with the same meaning in a collection, in the order they were typed. */
export type GlossaryGroup = {
  id: string;
  terms: GlossaryTerm[];
  /** The group's version, sent back with an edit. */
  version?: number | null;
  /** Who last changed the group, and when. */
  updatedBy?: UserRef | null;
  updatedAt?: string | null;
};

const glossaryPath = (collectionId: string): string => `/api/collections/${encodeURIComponent(collectionId)}/glossary`;

/** The collection's glossary groups, oldest first. */
export async function listGlossary(collectionId: string): Promise<GlossaryGroup[]> {
  const body = (await readJson(await fetch(glossaryPath(collectionId)))) as { groups?: GlossaryGroup[] };
  return body.groups ?? [];
}

/** Creates or replaces group [groupId]; repeating it stores nothing new. */
export async function putGlossaryGroup(collectionId: string, groupId: string, terms: GlossaryTerm[], version?: number): Promise<GlossaryGroup> {
  return (await mutate(`${glossaryPath(collectionId)}/${encodeURIComponent(groupId)}`, 'PUT', { terms }, version)) as GlossaryGroup;
}

/** Removes a group; one already gone is not an error. */
export async function deleteGlossaryGroup(collectionId: string, groupId: string): Promise<void> {
  await mutate(`${glossaryPath(collectionId)}/${encodeURIComponent(groupId)}`, 'DELETE');
}

/** A source unit's text as it was read, before corrections; null when the corrections changed nothing. */
export async function readSourceReading(collectionId: string, sourceId: string, revisionId?: string | null): Promise<string | null> {
  const revision = revisionId ? `?revision=${encodeURIComponent(revisionId)}` : '';
  const response = await fetch(
    `/api/collections/${encodeURIComponent(collectionId)}/sources/${encodeURIComponent(sourceId)}/reading${revision}`,
  );
  return ((await readJson(response)) as { reading?: string | null }).reading ?? null;
}

/** Makes a prompt the collection default for one role and answers with the id now in effect. */
export async function setCollectionPromptDefault(collectionId: string, role: PromptRole, promptId: string): Promise<string> {
  const body = (await mutate(
    `/api/collections/${encodeURIComponent(collectionId)}/prompt-defaults/${role}`,
    'PUT',
    { promptId },
  )) as { defaultId: string };
  return body.defaultId;
}

/**
 * One collection OCR-settings edit. Every field is optional and absent keeps what the collection has; a
 * profile id sent as an empty string clears that profile.
 */
export type CollectionOcrSettingsPatch = {
  language?: string;
  defaultMethod?: string;
  defaultImageExtraction?: ImageExtraction;
};

/** Saves any of a collection's OCR settings. Nothing is reprocessed; the next import or rescan snapshots them. */
export async function updateCollectionOcrSettings(
  collectionId: string,
  patch: CollectionOcrSettingsPatch,
  version?: number,
): Promise<Collection> {
  const body = (await mutate(
    `/api/collections/${encodeURIComponent(collectionId)}/ocr-languages`,
    'PATCH',
    patch,
    version,
  )) as { collection: CollectionResponse };
  return decodeCollection(body.collection);
}

/**
 * One deletion operation as the server reports it.
 *
 * It carries no managed or trash path: the ids, the phase, whether the deletion has finished, and — when
 * it stopped — the stable code whose remedy the UI writes in its own words.
 */
export type DeletionOperation = {
  operationId: string;
  kind: string;
  collectionId: string;
  collectionName: string;
  documentIds: string[];
  phase: string;
  terminal: boolean;
  errorCode?: string | null;
};

/** What an admitted deletion answers with: the operation to follow, its collection, and its phase. */
export type DeletionAdmission = { operationId: string; collectionId: string; phase: string };

/**
 * What an admitted document deletion answers with: the operation to follow, the collection it removes
 * from, the documents it targets, and the phase it has already recorded.
 */
export type DocumentDeletionAdmission = {
  operationId: string;
  collectionId: string;
  documentIds: string[];
  phase: string;
};

/**
 * Confirms a collection's permanent removal. The server admits it durably and answers before the
 * destructive phases run, so the caller follows the operation rather than waiting for the deletion.
 */
export async function deleteCollection(collectionId: string, confirmName: string): Promise<DeletionAdmission> {
  const body = (await mutate(
    `/api/collections/${encodeURIComponent(collectionId)}`,
    'DELETE',
    { confirmName },
  )) as DeletionAdmission;
  return body;
}

/**
 * Confirms the permanent removal of explicit documents from one collection. The server validates every
 * id against the active collection before it admits anything and answers before the destructive phases
 * run, so the caller follows the operation rather than waiting for the deletion.
 */
export async function deleteDocuments(
  collectionId: string,
  documentIds: string[],
): Promise<DocumentDeletionAdmission> {
  const body = (await mutate(
    `/api/collections/${encodeURIComponent(collectionId)}/documents/delete`,
    'POST',
    { documentIds, confirmed: true },
  )) as DocumentDeletionAdmission;
  return body;
}

/** One document a retry refused, and InfoScry's own sentence for the reason. */
export type RetryRejection = { documentId: string; reason: string; code?: string | null };

/** A retry may override its failed run's method; every request carries a stable client id. */
export type RetryOcrChoice = { method?: string; requestId?: string };
/**
 * What a retry asks for: the documents to read again, or every eligible one in the collection.
 *
 * The two are mutually exclusive because they are different requests — one may explain a document the user
 * named, and the other picks the set itself.
 */
export type RetryRequest =
  | ({ documentIds: string[] } & RetryOcrChoice)
  | ({ allEligible: true } & RetryOcrChoice);

/** What an admitted retry answers with: the attempts it queued and the documents it refused. */
export type RetryAdmission = {
  collectionId: string;
  acceptedJobIds: string[];
  rejected: RetryRejection[];
};

/**
 * Reads existing documents again from the managed copies InfoScry holds, keeping their identities.
 *
 * The server decides per document: some may be accepted (and appear as job ids) while others come back with
 * the sentence that says why they were not — already running, being deleted, or needing a tool this machine
 * does not have. It never copies or classifies bytes, so a retry cannot mistake the archive's own copy for a
 * duplicate of itself.
 */
export async function retryDocuments(collectionId: string, request: RetryRequest): Promise<RetryAdmission> {
  const body = (await mutate(
    `/api/collections/${encodeURIComponent(collectionId)}/documents/retry`,
    'POST',
    request,
  )) as RetryAdmission;
  return body;
}

/** What an Admin retry action has to show: the attempt it queued, or why there is none. */
export type RetryAttempt = { accepted: true; jobId: string } | { accepted: false; reason: string };

/** One deletion operation, terminal or not, read from the server's own record. */
export async function getDeletion(operationId: string): Promise<DeletionOperation> {
  const body = (await readJson(
    await fetch(`/api/deletions/${encodeURIComponent(operationId)}`),
  )) as { operation: DeletionOperation };
  return body.operation;
}

/** The deletions that still need work: what a reopened Admin restores as unfinished. */
export async function listUnfinishedDeletions(): Promise<DeletionOperation[]> {
  const body = (await readJson(await fetch('/api/deletions'))) as { deletions: DeletionOperation[] };
  return body.deletions;
}

/**
 * One mutation with the browser's CSRF token, retrying once after a server restart invalidates the
 * cached token (the same recovery the streaming calls use). A `DELETE` with an empty body needs the
 * same token, so this helper covers both.
 */
async function mutate(path: string, method: 'POST' | 'PUT' | 'PATCH' | 'DELETE', body?: unknown, version?: number): Promise<unknown> {
  // An edit names the version it was made against, so an edit someone else replaced meanwhile is refused.
  const ifMatch: Record<string, string> = version === undefined ? {} : { 'If-Match': `"${version}"` };
  const send = async (): Promise<Response> => fetch(path, {
    method,
    headers: body === undefined
      ? { [CSRF_HEADER]: await csrfToken(), ...ifMatch }
      : { 'Content-Type': 'application/json', [CSRF_HEADER]: await csrfToken(), ...ifMatch },
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  return readJson(await sendWithSessionRetry(send, 'CSRF_TOKEN_INVALID'));
}

/**
 * Sends a request and, if the server reports the session's CSRF token is stale, clears it and
 * retries once with a freshly fetched one. `send` is called again on retry so it picks up the new
 * token; a caller whose `signal` is already aborted skips the retry and lets the failure through.
 */
async function sendWithSessionRetry(send: () => Promise<Response>, staleCode: string, signal?: AbortSignal): Promise<Response> {
  let response = await send();
  if (!response.ok) {
    try {
      await readJson(response);
    } catch (failure) {
      if (!(failure instanceof ApiError) || failure.code !== staleCode || signal?.aborted) throw failure;
      sessionToken = null;
      response = await send();
    }
  }
  return response;
}

/**
 * The session's CSRF token, fetched once.
 *
 * It belongs to the browser's session, so it is not persisted anywhere: a reload asks again, and signing in
 * replaces it.
 */
async function csrfToken(): Promise<string> {
  if (sessionToken !== null) {
    return sessionToken;
  }
  const body = (await readJson(await fetch('/api/session'))) as { csrfToken?: string };
  if (typeof body.csrfToken !== 'string' || body.csrfToken === '') {
    throw new ApiError('SESSION_WITHOUT_TOKEN', 'the server did not issue a session token');
  }
  sessionToken = body.csrfToken;
  return sessionToken;
}

// ---- Accounts ----

export type UserRole = 'ADMIN' | 'USER';

export type User = {
  id: string;
  username: string;
  displayName: string;
  role: UserRole;
  active: boolean;
  mustChangePassword: boolean;
  createdAt: string;
  updatedAt: string;
  lastSignInAt?: string | null;
};

export type AccessToken = {
  id: string;
  name: string;
  createdAt: string;
  expiresAt?: string | null;
  lastUsedAt?: string | null;
  revokedAt?: string | null;
};

/** Called when the server says the browser is no longer signed in, so the page can show the sign-in form. */
let signedOutListener: (() => void) | null = null;

export function onSignedOut(listener: (() => void) | null): void {
  signedOutListener = listener;
}

/** The signed-in user, or null when this browser has no valid session. */
export async function readSession(): Promise<User | null> {
  const body = (await readJson(await fetch('/api/session'))) as { user?: User | null; csrfToken?: string | null };
  sessionToken = body.csrfToken ?? null;
  return body.user ?? null;
}

/** Signs in; the server sets the session cookie, and the CSRF token it answers with is kept for mutations. */
export async function signIn(username: string, password: string): Promise<User> {
  const response = await fetch('/api/auth/sign-in', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ username, password }),
  });
  const body = (await readJson(response)) as { user: User; csrfToken: string };
  sessionToken = body.csrfToken;
  return body.user;
}

export async function signOut(): Promise<void> {
  await readJson(await fetch('/api/auth/sign-out', { method: 'POST', headers: sessionToken ? { [CSRF_HEADER]: sessionToken } : {} }));
  sessionToken = null;
}

export async function changePassword(currentPassword: string, newPassword: string): Promise<void> {
  await mutate('/api/me/password', 'POST', { currentPassword, newPassword });
}

export async function updateDisplayName(displayName: string): Promise<User> {
  return ((await mutate('/api/me', 'PATCH', { displayName })) as { user: User }).user;
}

export async function listAccessTokens(): Promise<AccessToken[]> {
  return ((await readJson(await fetch('/api/me/tokens'))) as { tokens: AccessToken[] }).tokens;
}

/** Creates a personal access token; [value] is the only time the token itself is shown. */
export async function createAccessToken(name: string, expiresInDays: number | null): Promise<{ token: AccessToken; value: string }> {
  return (await mutate('/api/me/tokens', 'POST', { name, expiresInDays })) as { token: AccessToken; value: string };
}

export async function revokeAccessToken(id: string): Promise<void> {
  await mutate(`/api/me/tokens/${encodeURIComponent(id)}`, 'DELETE');
}

export async function listUsers(): Promise<User[]> {
  return ((await readJson(await fetch('/api/users'))) as { users: User[] }).users;
}

/** Creates a user, or answers the existing one unchanged (`created: false`, no password) when the name is taken. */
export async function createUser(username: string, displayName: string | null, role: UserRole): Promise<{ user: User; created: boolean; oneTimePassword?: string | null }> {
  return (await mutate('/api/users', 'POST', { username, displayName, role })) as { user: User; created: boolean; oneTimePassword?: string | null };
}

export async function updateUser(id: string, change: { displayName?: string; role?: UserRole; active?: boolean }): Promise<User> {
  return ((await mutate(`/api/users/${encodeURIComponent(id)}`, 'PATCH', change)) as { user: User }).user;
}

export async function resetUserPassword(id: string): Promise<string> {
  return ((await mutate(`/api/users/${encodeURIComponent(id)}/password-reset`, 'POST')) as { oneTimePassword: string }).oneTimePassword;
}

// ---- Memberships ----

export type CollectionRole = 'OWNER' | 'EDITOR' | 'READER';

export type Member = {
  userId: string;
  username: string;
  displayName: string;
  active: boolean;
  role: CollectionRole;
  addedAt: string;
};

export type DirectoryEntry = { id: string; username: string; displayName: string };

/** A collection's members, and the caller's own role there (null for an administrator who is not a member). */
export async function listMembers(collectionId: string): Promise<{ members: Member[]; callerRole: CollectionRole | null }> {
  const body = (await readJson(await fetch(`/api/collections/${encodeURIComponent(collectionId)}/members`))) as {
    members: Member[];
    callerRole?: CollectionRole | null;
  };
  return { members: body.members, callerRole: body.callerRole ?? null };
}

/** Adds a member or changes their role; setting the role they have changes nothing. */
export async function putMember(collectionId: string, userId: string, role: CollectionRole): Promise<Member> {
  const path = `/api/collections/${encodeURIComponent(collectionId)}/members/${encodeURIComponent(userId)}`;
  return ((await mutate(path, 'PUT', { role })) as { member: Member }).member;
}

export async function removeMember(collectionId: string, userId: string): Promise<void> {
  await mutate(`/api/collections/${encodeURIComponent(collectionId)}/members/${encodeURIComponent(userId)}`, 'DELETE');
}

/** Active users an owner can add: ids and names only. */
export async function listUserDirectory(): Promise<DirectoryEntry[]> {
  return ((await readJson(await fetch('/api/users/directory'))) as { users: DirectoryEntry[] }).users;
}

async function readJson(response: Response): Promise<unknown> {
  const text = await response.text();
  let body: unknown = null;
  if (text !== '') {
    try {
      body = JSON.parse(text);
    } catch {
      throw new ApiError('INVALID_RESPONSE', `the server answered ${response.status} with a body that is not JSON`);
    }
  }
  if (!response.ok) {
    const error = (body as { error?: { code?: string; message?: string; details?: Record<string, string> } } | null)?.error;
    if (response.status === 401 && error?.code === 'AUTHENTICATION_REQUIRED') signedOutListener?.();
    throw new ApiError(error?.code ?? `HTTP_${response.status}`, error?.message ?? response.statusText, response.status, error?.details ?? null);
  }
  return body;
}

// ---- rescanning one document ----

/** The settings one operation is bound to; nulls are omitted from the wire. */
export type OcrSettingsSnapshot = {
  engine: OcrEngine;
  mode: OcrImportMode;
  language: string;
  extractorVersion: string;
  transcriptionPromptVersion: number;
  externalPageLimit: number;
  transcriptionProfileRevisionId?: string | null;
  toolVersion?: string | null;
  modelVersion?: string | null;
  renderDpi?: number | null;
  autoValidationId?: string | null;
  runtimeIdentity?: string | null;
};

/** Where one stage of a rescan would dispatch; `endpoint` is empty for a provider's own default. */
export type OcrNamedDestination = {
  role: string;
  engine: OcrEngine;
  scope: OcrEndpointScope;
  endpoint: string;
  model: string;
  profileRevisionId?: string | null;
};

/** What a rescan would do. A missing price is not a zero price: see `costUnavailableReason`. */
export type RescanPreview = {
  previewId: string;
  documentId: string;
  baseRevisionId?: string | null;
  managedHash: string;
  snapshot: OcrSettingsSnapshot;
  selection: RescanSelection;
  method?: string;
  pageTotal?: number | null;
  /** Every page the document has; `pageTotal` is only the pages a rescan reads. */
  documentPages?: number | null;
  externalPageUpperBound?: number | null;
  destinations: OcrNamedDestination[];
  costEstimate?: { amountUsd: number; basis: string } | null;
  costUnavailableReason?: string | null;
  external?: boolean;
  destination?: string;
  estimatedCostUsd?: number | null;
  costBasis?: string | null;
  previewHash?: string;
  expiresAt?: string;
};

/** A rescan reads the automatic default or exactly the canonical zero-based page ordinals. */
export type RescanSelection =
  | { mode: 'automatic' }
  | { mode: 'explicit'; ordinals: number[] };

export type RescanStarted = OcrOperation;

export type OcrOperationStage =
  | 'PREFLIGHT'
  | 'OCR'
  | 'CHUNKING'
  | 'EMBEDDING'
  | 'INDEXING'
  | 'COMPLETE'
  | 'FAILED'
  | 'CANCELLED'
  | 'NEEDS_TOOL';

/** External page and call counts recorded for one reading operation. */
export type OcrExternalAccount = {
  distinctPages: number;
  calls: number;
  allowance: number;
};

/** One durable rescan operation: no page text, no path, no provider message. */
export type OcrOperation = {
  operationId: string;
  collectionId: string;
  documentId: string;
  jobId?: string | null;
  baseRevisionId?: string | null;
  candidateRevisionId?: string | null;
  snapshot: OcrSettingsSnapshot;
  selection: RescanSelection;
  managedSha256: string;
  stage: OcrOperationStage;
  pageTotal?: number | null;
  pagesCommitted: number;
  pagesFailed: number;
  external: OcrExternalAccount;
  errorCode?: string | null;
  errorMessage?: string | null;
  requestId: string;
  createdAt: string;
  updatedAt: string;
};

function ocrPath(collectionId: string, documentId: string): string {
  return `/api/collections/${encodeURIComponent(collectionId)}/documents/${encodeURIComponent(documentId)}/ocr`;
}

/** What a rescan would do, without reading a page or sending anything anywhere. */
export async function previewRescan(
  collectionId: string,
  documentId: string,
  method: string,
  selection?: RescanSelection,
  imageExtraction?: ImageExtraction,
): Promise<RescanPreview> {
  const body = imageExtraction === undefined ? { method, selection } : { method, selection, imageExtraction };
  return (await mutate(`${ocrPath(collectionId, documentId)}/preview`, 'POST', body)) as RescanPreview;
}

export async function startRescan(
  collectionId: string,
  documentId: string,
  body: { previewId: string; requestId: string; entityExtraction?: EntityChoice },
): Promise<RescanStarted> {
  return (await mutate(`${ocrPath(collectionId, documentId)}/rescan`, 'POST', body)) as RescanStarted;
}

/** Admits a previewed rescan; the same request id with the same body answers with the same operation. */
export async function admitRescan(
  collectionId: string,
  documentId: string,
  previewId: string,
  requestId: string,
): Promise<OcrOperation> {
  return (await mutate(`${ocrPath(collectionId, documentId)}/rescan`, 'POST', {
    previewId,
    requestId,
  })) as OcrOperation;
}

export async function getRescanOperation(
  collectionId: string,
  documentId: string,
  operationId: string,
): Promise<OcrOperation> {
  return (await readJson(
    await fetch(`${ocrPath(collectionId, documentId)}/operations/${encodeURIComponent(operationId)}`),
  )) as OcrOperation;
}

/** One document's operations, newest first. */
export async function listRescanOperations(collectionId: string, documentId: string): Promise<OcrOperation[]> {
  const body = (await readJson(await fetch(`${ocrPath(collectionId, documentId)}/operations`))) as {
    operations: OcrOperation[];
  };
  return body.operations;
}

/** A durable cancellation request; a running attempt ends the operation between pages. */
export async function cancelRescan(
  collectionId: string,
  documentId: string,
  operationId: string,
): Promise<OcrOperation> {
  return (await mutate(
    `${ocrPath(collectionId, documentId)}/operations/${encodeURIComponent(operationId)}/cancel`,
    'POST',
  )) as OcrOperation;
}

/** Repeat-safe request to continue a stopped scan using its admitted selection and checkpoints. */
export async function resumeRescan(
  collectionId: string,
  documentId: string,
  operationId: string,
): Promise<OcrOperation> {
  return (await mutate(
    `${ocrPath(collectionId, documentId)}/operations/${encodeURIComponent(operationId)}/resume`,
    'POST',
  )) as OcrOperation;
}

/** What the rescan behind a revision was configured with; absent for an import or a restore. */
export type RevisionReading = {
  engine: string;
  mode: string;
  language: string;
  toolVersion?: string | null;
  modelVersion?: string | null;
  transcriptionModel?: string | null;
};

/** How a revision's pages differ from its parent. */
export type PageChanges = {
  unchanged: number;
  added: number;
  automatic: number;
  manual: number;
  unknown: number;
  restored: number;
  notPublished: number;
};

/** One published text version with the provenance the archive recorded; nothing here is guessed. */
/** A person's decision on a published reading. */
export type PageDecision = { decision: 'APPROVE' | 'REJECT'; decidedBy?: UserRef | null; decidedAt: string };

export type RevisionView = {
  /** The person whose run or edit produced this revision. */
  createdBy?: UserRef | null;
  /** Whether someone approved or rejected this reading, and who. */
  decision?: PageDecision | null;
  revisionId: string;
  parentRevisionId?: string | null;
  state: string;
  provenance: string;
  createdAt: string;
  active: boolean;
  pageCount: number;
  publishedAt?: string | null;
  restoredFromRevisionId?: string | null;
  reading?: RevisionReading | null;
  extractionMethods?: string[];
  pageChanges?: PageChanges;
  noOcrNeeded?: boolean;
  /** What each correction rule changed in this revision; absent or empty when none did. */
  corrections?: { find: string; replace: string; matches: number }[];
};

export type RevisionsResponse = {
  revisions: RevisionView[];
  total: number;
  activeRevisionId?: string | null;
};

/** The document's published history, including its active revision. */
export async function listDocumentRevisions(
  collectionId: string,
  documentId: string,
  offset = 0,
  limit = 1,
): Promise<RevisionsResponse> {
  return (await readJson(
    await fetch(`${ocrPath(collectionId, documentId)}/revisions?offset=${offset}&limit=${limit}`),
  )) as RevisionsResponse;
}

/** One restore request as the server stores it; `phase` is STAGED, PUBLISHED or FAILED. */
export type RestoreOperation = {
  restoreId: string;
  documentId: string;
  requestId: string;
  expectedRevisionId: string;
  restoredFromRevisionId: string;
  newRevisionId: string;
  phase: string;
  errorCode?: string | null;
  errorMessage?: string | null;
  createdAt: string;
  updatedAt: string;
};

/**
 * Restores a historical revision as a new one. Nothing is rescanned. The same request id with the same body
 * answers with the same operation; `expectedRevisionId` is the active revision the person was looking at.
 */
export async function restoreRevision(
  collectionId: string,
  documentId: string,
  requestId: string,
  expectedRevisionId: string,
  restoreRevisionId: string,
): Promise<RestoreOperation> {
  return (await mutate(`${ocrPath(collectionId, documentId)}/restore`, 'POST', {
    requestId,
    expectedRevisionId,
    restoreRevisionId,
  })) as RestoreOperation;
}

export async function getRestoreOperation(
  collectionId: string,
  documentId: string,
  restoreId: string,
): Promise<RestoreOperation> {
  return (await readJson(
    await fetch(`${ocrPath(collectionId, documentId)}/restores/${encodeURIComponent(restoreId)}`),
  )) as RestoreOperation;
}

/**
 * Approves or rejects a published reading. A rejection restores [restoreRevisionId] (the text before the
 * reading). The first decision for a revision decides: when someone else already decided, the answer is their
 * decision with `decidedHere: false`, and no restore is started.
 */
export async function decidePage(
  collectionId: string,
  documentId: string,
  revisionId: string,
  decision: 'APPROVE' | 'REJECT',
  reject?: { requestId: string; restoreRevisionId: string },
): Promise<{ decision: PageDecision; decidedHere: boolean; restore?: RestoreOperation | null }> {
  return (await mutate(`${ocrPath(collectionId, documentId)}/decisions`, 'POST', {
    revisionId,
    decision,
    requestId: reject?.requestId,
    restoreRevisionId: reject?.restoreRevisionId,
  })) as { decision: PageDecision; decidedHere: boolean; restore?: RestoreOperation | null };
}
