import { cleanup, fireEvent, render, screen, waitFor } from '@testing-library/svelte';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import * as api from './api';
import { ApiError } from './api';
import OntologyEditor from './OntologyEditor.svelte';

vi.mock('./api', async (importOriginal) => ({
  ...(await importOriginal<typeof import('./api')>()),
  putEntityOntology: vi.fn(),
}));

const vehicle: api.OntologyType = {
  name: 'VEHICLE',
  description: 'Cars and trucks',
  properties: [{ name: 'weight', kind: 'NUMBER', unit: 'kg' }, { name: 'fuel', kind: 'CHOICE', options: ['diesel', 'petrol'] }],
};

describe('OntologyEditor', () => {
  beforeEach(() => {
    vi.clearAllMocks();
    vi.mocked(api.putEntityOntology).mockImplementation(async (_, ontology) => ({ version: ontology.version + 1, types: ontology.types }));
  });
  afterEach(cleanup);

  const open = (props: Record<string, unknown> = {}) => {
    const callbacks = { onSaved: vi.fn(), onReload: vi.fn(async () => {}), onExtractAgain: vi.fn() };
    const view = render(OntologyEditor, { collectionId: 'c1', ontology: { version: 3, types: [] }, ready: true, canEdit: true, ...callbacks, ...props });
    return { ...view, ...callbacks };
  };

  it('shows readers what is extracted without an edit button', () => {
    open({ canEdit: false, ontology: { version: 3, types: [vehicle] } });
    expect(screen.getByText(/People, Organizations, Places, Events, Vehicle/)).toBeTruthy();
    expect(screen.getByText('Cars and trucks')).toBeTruthy();
    expect(screen.getByText(/Weight \(number, kg\); Fuel \(one of: diesel, petrol\)/)).toBeTruthy();
    expect(screen.queryByRole('button', { name: 'Edit types and properties' })).toBeNull();
  });

  it('lets an editor add a type with readable names and saves identifiers', async () => {
    const { onSaved } = open();
    await fireEvent.click(screen.getByRole('button', { name: 'Edit types and properties' }));
    await fireEvent.click(screen.getByRole('button', { name: 'Add type' }));
    await fireEvent.input(screen.getByLabelText('Type name'), { target: { value: 'Court case' } });
    expect(screen.getByText('Saved as COURT_CASE.')).toBeTruthy();
    await fireEvent.input(screen.getByLabelText(/What counts as a court case\?/), { target: { value: 'A case heard in court' } });
    await fireEvent.click(screen.getByRole('button', { name: 'Add property to Court case' }));
    await fireEvent.input(screen.getByLabelText('Property name'), { target: { value: 'Verdict' } });
    await fireEvent.change(screen.getByLabelText('Property kind'), { target: { value: 'CHOICE' } });
    expect(screen.getByText(/uses one of these words/)).toBeTruthy();
    await fireEvent.input(screen.getByLabelText('Option 1'), { target: { value: 'guilty' } });
    await fireEvent.click(screen.getByRole('button', { name: 'Add option' }));
    await fireEvent.input(screen.getByLabelText('Option 2'), { target: { value: 'acquitted' } });
    await fireEvent.click(screen.getByRole('button', { name: 'Save types' }));
    await waitFor(() => expect(api.putEntityOntology).toHaveBeenCalledWith('c1', {
      version: 3,
      types: [{ name: 'COURT_CASE', description: 'A case heard in court', properties: [{ name: 'verdict', kind: 'CHOICE', options: ['guilty', 'acquitted'] }] }],
    }));
    expect(onSaved).toHaveBeenCalled();
  });

  it('adds a property to a built-in type', async () => {
    open();
    await fireEvent.click(screen.getByRole('button', { name: 'Edit types and properties' }));
    await fireEvent.click(screen.getByRole('button', { name: 'Add property to People' }));
    await fireEvent.input(screen.getByLabelText('Property name'), { target: { value: 'Height' } });
    await fireEvent.change(screen.getByLabelText('Property kind'), { target: { value: 'NUMBER' } });
    expect(screen.getByText(/spelled exactly like this/)).toBeTruthy();
    await fireEvent.input(screen.getByLabelText('Unit'), { target: { value: 'cm' } });
    await fireEvent.click(screen.getByRole('button', { name: 'Save types' }));
    await waitFor(() => expect(api.putEntityOntology).toHaveBeenCalledWith('c1', expect.objectContaining({
      types: [expect.objectContaining({ name: 'PERSON', properties: [{ name: 'height', kind: 'NUMBER', unit: 'cm' }] })],
    })));
  });

  it('marks each problem at its field and sends nothing', async () => {
    open();
    await fireEvent.click(screen.getByRole('button', { name: 'Edit types and properties' }));
    await fireEvent.click(screen.getByRole('button', { name: 'Add type' }));
    await fireEvent.input(screen.getByLabelText('Type name'), { target: { value: 'Person' } });
    await fireEvent.click(screen.getByRole('button', { name: 'Save types' }));
    expect(await screen.findByText('Fix the marked fields before saving.')).toBeTruthy();
    expect(screen.getByText(/People is built in/)).toBeTruthy();
    expect(screen.getByText(/Describe what counts as this type/)).toBeTruthy();
    const name = screen.getByLabelText('Type name');
    expect(name.getAttribute('aria-invalid')).toBe('true');
    expect(document.activeElement).toBe(name);
    expect(api.putEntityOntology).not.toHaveBeenCalled();
  });

  it('shows the server message when the server refuses', async () => {
    vi.mocked(api.putEntityOntology).mockRejectedValueOnce(new ApiError('INVALID_REQUEST', 'VEHICLE.weight needs a unit, such as kg.', 400));
    open({ ontology: { version: 3, types: [vehicle] } });
    await fireEvent.click(screen.getByRole('button', { name: 'Edit types and properties' }));
    await fireEvent.click(screen.getByRole('button', { name: 'Save types' }));
    expect(await screen.findByText('VEHICLE.weight needs a unit, such as kg.')).toBeTruthy();
  });

  it('keeps the draft after an edit conflict and shows what the other person saved', async () => {
    vi.mocked(api.putEntityOntology).mockRejectedValueOnce(new ApiError('EDIT_CONFLICT', 'Someone changed this', 409));
    const view = open();
    view.onReload.mockImplementation(async () => {
      await view.rerender({ ontology: { version: 4, types: [{ name: 'SHIP', description: 'Their ship', properties: [] }] } });
    });
    await fireEvent.click(screen.getByRole('button', { name: 'Edit types and properties' }));
    await fireEvent.click(screen.getByRole('button', { name: 'Add type' }));
    await fireEvent.input(screen.getByLabelText('Type name'), { target: { value: 'Vehicle' } });
    await fireEvent.input(screen.getByLabelText(/What counts as a vehicle\?/), { target: { value: 'Cars' } });
    await fireEvent.click(screen.getByRole('button', { name: 'Save types' }));
    expect(await screen.findByText(/Someone saved other types meanwhile/)).toBeTruthy();
    expect(screen.getByText('Their ship')).toBeTruthy();
    expect(screen.getByLabelText('Type name')).toHaveProperty('value', 'Vehicle');
    await fireEvent.click(await screen.findByRole('button', { name: 'Save types' }));
    await waitFor(() => expect(api.putEntityOntology).toHaveBeenLastCalledWith('c1', expect.objectContaining({ version: 4 })));
  });

  it('asks before discarding changes', async () => {
    open();
    await fireEvent.click(screen.getByRole('button', { name: 'Edit types and properties' }));
    await fireEvent.click(screen.getByRole('button', { name: 'Add type' }));
    await fireEvent.click(screen.getByRole('button', { name: 'Cancel' }));
    expect(screen.getByText('Discard your changes?')).toBeTruthy();
    await fireEvent.click(screen.getByRole('button', { name: 'Keep editing' }));
    expect(screen.getByRole('button', { name: 'Add type' })).toBeTruthy();
    await fireEvent.click(screen.getByRole('button', { name: 'Cancel' }));
    await fireEvent.click(screen.getByRole('button', { name: 'Discard' }));
    expect(screen.getByRole('button', { name: 'Edit types and properties' })).toBeTruthy();
  });

  it('leaves without asking when nothing changed', async () => {
    open();
    await fireEvent.click(screen.getByRole('button', { name: 'Edit types and properties' }));
    await fireEvent.click(screen.getByRole('button', { name: 'Cancel' }));
    expect(screen.getByRole('button', { name: 'Edit types and properties' })).toBeTruthy();
  });

  it('after saving, explains what happens to passages already read and offers to extract again', async () => {
    const { onExtractAgain } = open({ ontology: { version: 3, types: [vehicle] } });
    await fireEvent.click(screen.getByRole('button', { name: 'Edit types and properties' }));
    await fireEvent.click(screen.getByRole('button', { name: 'Save types' }));
    expect(await screen.findByText(/Passages already read keep their earlier values until you extract again/)).toBeTruthy();
    await fireEvent.click(screen.getByRole('button', { name: 'Extract again…' }));
    expect(onExtractAgain).toHaveBeenCalled();
  });

  it('clears the unit and options when the kind changes', async () => {
    open();
    await fireEvent.click(screen.getByRole('button', { name: 'Edit types and properties' }));
    await fireEvent.click(screen.getByRole('button', { name: 'Add property to Places' }));
    await fireEvent.change(screen.getByLabelText('Property kind'), { target: { value: 'NUMBER' } });
    await fireEvent.input(screen.getByLabelText('Unit'), { target: { value: 'km' } });
    await fireEvent.change(screen.getByLabelText('Property kind'), { target: { value: 'CHOICE' } });
    expect(screen.queryByLabelText('Unit')).toBeNull();
    await fireEvent.change(screen.getByLabelText('Property kind'), { target: { value: 'TEXT' } });
    expect(screen.queryByLabelText('Option 1')).toBeNull();
  });
});
