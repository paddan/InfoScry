import type { OntologyProperty, OntologyType } from './api';

/** The built-in types every passage is read for; a collection can add properties to them. */
export const CORE_TYPES: { name: string; label: string; singular: string }[] = [
  { name: 'PERSON', label: 'People', singular: 'person' },
  { name: 'ORGANIZATION', label: 'Organizations', singular: 'organization' },
  { name: 'PLACE', label: 'Places', singular: 'place' },
  { name: 'EVENT', label: 'Events', singular: 'event' },
];

export type PropertyKind = OntologyProperty['kind'];

export const KIND_LABELS: Record<PropertyKind, string> = {
  TEXT: 'Text',
  NUMBER: 'Number with a unit',
  DATE: 'Date',
  CHOICE: 'One of a list',
};

/** What the reader of the passage must find for a value of each kind to be kept. */
export const KIND_HINTS: Record<PropertyKind, string> = {
  TEXT: 'Words copied from the passage, such as a registration number.',
  NUMBER: 'Kept only when the passage writes the number followed by this unit, spelled exactly like this (kg does not match kilograms).',
  DATE: 'Kept only when the passage writes the date as YYYY-MM-DD, such as 1944-06-06.',
  CHOICE: 'Kept only when the passage uses one of these words. Case does not matter.',
};

export type DraftProperty = { label: string; original: string | null; kind: PropertyKind; unit: string; options: string[] };
export type DraftCustomType = { label: string; original: string | null; description: string; properties: DraftProperty[] };
export type DraftCoreType = { name: string; description: string | null; properties: DraftProperty[] };
export type OntologyDraft = { core: DraftCoreType[]; custom: DraftCustomType[] };

const LETTERS_ONLY = (text: string): string => text.normalize('NFD').replace(/\p{M}/gu, '');

/** "Court case" → COURT_CASE: what a type is saved as. */
export function typeIdentifier(label: string): string {
  return LETTERS_ONLY(label).trim().toUpperCase().replace(/[^A-Z0-9]+/g, '_').replace(/^_+|_+$/g, '');
}

/** "Gross weight" → gross_weight: what a property is saved as. */
export function propertyIdentifier(label: string): string {
  return LETTERS_ONLY(label).trim().toLowerCase().replace(/[^a-z0-9]+/g, '_').replace(/^_+|_+$/g, '');
}

/** COURT_CASE → "Court case". */
export function humanize(identifier: string): string {
  const words = identifier.replace(/_+/g, ' ').trim().toLowerCase();
  return words.charAt(0).toUpperCase() + words.slice(1);
}

/** The name people read for a type: the built-in plural, or the saved identifier made readable. */
export function typeLabel(name: string): string {
  return CORE_TYPES.find((type) => type.name === name)?.label ?? humanize(name);
}

function propertyDraft(property: OntologyProperty): DraftProperty {
  return {
    label: humanize(property.name),
    original: property.name,
    kind: property.kind,
    unit: property.unit ?? '',
    options: [...(property.options ?? [])],
  };
}

export function draftOf(types: OntologyType[]): OntologyDraft {
  const core = CORE_TYPES.map((builtIn) => {
    const saved = types.find((type) => type.name === builtIn.name);
    return { name: builtIn.name, description: saved?.description ?? null, properties: (saved?.properties ?? []).map(propertyDraft) };
  });
  const custom = types
    .filter((type) => !CORE_TYPES.some((builtIn) => builtIn.name === type.name))
    .map((type) => ({ label: humanize(type.name), original: type.name, description: type.description, properties: type.properties.map(propertyDraft) }));
  return { core, custom };
}

/** A saved name stays as it was unless its label was edited, so legacy names are never renamed by accident. */
function savedTypeName(type: DraftCustomType): string {
  return type.original !== null && humanize(type.original) === type.label ? type.original : typeIdentifier(type.label);
}

function savedPropertyName(property: DraftProperty): string {
  return property.original !== null && humanize(property.original) === property.label ? property.original : propertyIdentifier(property.label);
}

export function typeNameOf(type: DraftCustomType): string { return savedTypeName(type); }
export function propertyNameOf(property: DraftProperty): string { return savedPropertyName(property); }

function propertyOf(property: DraftProperty): OntologyProperty {
  const result: OntologyProperty = { name: savedPropertyName(property), kind: property.kind };
  if (property.kind === 'NUMBER') result.unit = property.unit.trim();
  if (property.kind === 'CHOICE') result.options = property.options.map((option) => option.trim());
  return result;
}

export function typesFromDraft(draft: OntologyDraft): OntologyType[] {
  const core = draft.core
    .filter((type) => type.properties.length > 0)
    .map((type) => ({
      name: type.name,
      description: type.description ?? `Adds properties to the built-in ${typeLabel(type.name).toLowerCase()} type.`,
      properties: type.properties.map(propertyOf),
    }));
  const custom = draft.custom.map((type) => ({
    name: savedTypeName(type),
    description: type.description.trim(),
    properties: type.properties.map(propertyOf),
  }));
  return [...core, ...custom];
}

const optionKey = (option: string): string => option.normalize('NFC').replace(/\s+/g, ' ').trim().toLowerCase();

function propertyErrors(properties: DraftProperty[], prefix: string, errors: Map<string, string>): void {
  const seen = new Set<string>();
  properties.forEach((property, index) => {
    const at = `${prefix}.properties.${index}`;
    const name = savedPropertyName(property);
    if (property.label.trim() === '') errors.set(`${at}.label`, 'Give the property a name.');
    else if (!/^[A-Za-z][A-Za-z0-9_]*$/.test(name)) errors.set(`${at}.label`, 'Start the name with a letter.');
    else if (seen.has(name.toLowerCase())) errors.set(`${at}.label`, 'This property is named twice.');
    seen.add(name.toLowerCase());
    if (property.kind === 'NUMBER' && property.unit.trim() === '') errors.set(`${at}.unit`, 'Enter the unit the text uses, such as kg.');
    if (property.kind === 'CHOICE') {
      const keys = property.options.map(optionKey);
      if (keys.length === 0) errors.set(`${at}.options`, 'Add at least one option.');
      else if (keys.some((key) => key === '')) errors.set(`${at}.options`, 'Fill in or remove the empty option.');
      else if (new Set(keys).size !== keys.length) errors.set(`${at}.options`, 'Two options differ only in case or spacing.');
    }
  });
}

/** Problems keyed by field path (custom.0.label, core.1.properties.0.unit); empty when the draft can be saved. */
export function draftErrors(draft: OntologyDraft): Map<string, string> {
  const errors = new Map<string, string>();
  draft.core.forEach((type, index) => propertyErrors(type.properties, `core.${index}`, errors));
  const seen = new Set<string>();
  draft.custom.forEach((type, index) => {
    const at = `custom.${index}`;
    const name = savedTypeName(type);
    const builtIn = CORE_TYPES.find((core) => core.name === name || typeIdentifier(core.label) === name);
    if (type.label.trim() === '') errors.set(`${at}.label`, 'Give the type a name.');
    else if (builtIn) errors.set(`${at}.label`, `${builtIn.label} is built in: add properties to it under Built-in types instead.`);
    else if (!/^[A-Z][A-Z0-9_]*$/.test(name)) errors.set(`${at}.label`, 'Start the name with a letter.');
    else if (seen.has(name)) errors.set(`${at}.label`, 'This type is named twice.');
    seen.add(name);
    if (type.description.trim() === '') errors.set(`${at}.description`, 'Describe what counts as this type, so the model knows what to look for.');
    propertyErrors(type.properties, at, errors);
  });
  return errors;
}
