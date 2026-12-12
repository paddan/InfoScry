import { describe, expect, it } from 'vitest';
import {
  CORE_TYPES,
  draftOf,
  draftErrors,
  humanize,
  propertyIdentifier,
  typeIdentifier,
  typeLabel,
  typesFromDraft,
} from './ontology';

describe('ontology helpers', () => {
  it('derives identifiers from what people type', () => {
    expect(typeIdentifier('Vehicle')).toBe('VEHICLE');
    expect(typeIdentifier('  Court case ')).toBe('COURT_CASE');
    expect(typeIdentifier('Fartyg på väg')).toBe('FARTYG_PA_VAG');
    expect(typeIdentifier('2nd thing')).toBe('2ND_THING');
    expect(propertyIdentifier('Gross weight')).toBe('gross_weight');
    expect(propertyIdentifier('Höjd')).toBe('hojd');
  });

  it('labels core and collection types readably', () => {
    expect(typeLabel('PERSON')).toBe('People');
    expect(typeLabel('COURT_CASE')).toBe('Court case');
    expect(humanize('gross_weight')).toBe('Gross weight');
  });

  it('round-trips saved definitions through a draft without renaming them', () => {
    const saved = [
      { name: 'PERSON', description: 'Adds properties to people.', properties: [{ name: 'height', kind: 'NUMBER' as const, unit: 'cm' }] },
      { name: 'VEHICLE', description: 'Registered vehicles', properties: [{ name: 'grossWeight', kind: 'NUMBER' as const, unit: 'kg' }] },
    ];
    const draft = draftOf(saved);
    expect(draft.core.map((type) => type.name)).toEqual(CORE_TYPES.map((type) => type.name));
    expect(draft.core[0].properties[0].label).toBe('Height');
    expect(draft.custom[0].label).toBe('Vehicle');
    expect(typesFromDraft(draft)).toEqual(saved);
  });

  it('leaves out built-in types without added properties', () => {
    const draft = draftOf([]);
    expect(typesFromDraft(draft)).toEqual([]);
    draft.core[2].properties.push({ label: 'Country', original: null, kind: 'TEXT', unit: '', options: [] });
    expect(typesFromDraft(draft)).toEqual([
      { name: 'PLACE', description: 'Adds properties to the built-in places type.', properties: [{ name: 'country', kind: 'TEXT' }] },
    ]);
  });

  it('reports problems per field', () => {
    const draft = draftOf([]);
    draft.custom.push(
      { label: '', original: null, description: '', properties: [] },
      { label: 'Person', original: null, description: 'x', properties: [] },
      {
        label: 'Vehicle', original: null, description: 'Cars', properties: [
          { label: 'Weight', original: null, kind: 'NUMBER', unit: ' ', options: [] },
          { label: 'weight', original: null, kind: 'TEXT', unit: '', options: [] },
          { label: 'Color', original: null, kind: 'CHOICE', unit: '', options: ['Red', 'red ', ''] },
        ],
      },
      { label: 'Vehicle', original: null, description: 'Again', properties: [] },
    );
    const errors = draftErrors(draft);
    expect(errors.get('custom.0.label')).toBe('Give the type a name.');
    expect(errors.get('custom.0.description')).toMatch(/Describe/);
    expect(errors.get('custom.1.label')).toMatch(/built in/);
    expect(errors.get('custom.2.properties.0.unit')).toMatch(/unit/);
    expect(errors.get('custom.2.properties.1.label')).toMatch(/twice/);
    expect(errors.get('custom.2.properties.2.options')).toMatch(/empty|differ/);
    expect(errors.get('custom.3.label')).toMatch(/twice/);
    expect(errors.has('custom.2.label')).toBe(false);
  });

  it('accepts a complete draft', () => {
    const draft = draftOf([]);
    draft.custom.push({
      label: 'Vehicle', original: null, description: 'Cars and trucks', properties: [
        { label: 'Weight', original: null, kind: 'NUMBER', unit: 'kg', options: [] },
        { label: 'Fuel', original: null, kind: 'CHOICE', unit: '', options: ['diesel', 'petrol'] },
      ],
    });
    expect(draftErrors(draft).size).toBe(0);
    expect(typesFromDraft(draft)).toEqual([{
      name: 'VEHICLE', description: 'Cars and trucks', properties: [
        { name: 'weight', kind: 'NUMBER', unit: 'kg' },
        { name: 'fuel', kind: 'CHOICE', options: ['diesel', 'petrol'] },
      ],
    }]);
  });
});
