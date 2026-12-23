import { cleanup, render, screen } from '@testing-library/svelte';
import { afterEach, describe, expect, it, vi } from 'vitest';
import MarkdownAnswer from './MarkdownAnswer.svelte';
import type { AskEvidence } from './api';

const source = (id: string): AskEvidence => ({
  id, documentId: 'doc-1', unitId: 'unit-1', locator: {}, locatorLabel: 'Page 4', documentTitle: 'Treaty.pdf',
});

const show = (text: string, evidence: AskEvidence[] = []) =>
  render(MarkdownAnswer, { props: { text, evidence, label: 'Answer', onOpenSource: vi.fn() } });

describe('MarkdownAnswer', () => {
  afterEach(cleanup);

  it('keeps a single line break inside a paragraph', () => {
    show('Name: Ada\nBorn: 1815');
    const paragraph = screen.getByText(/Name: Ada/);
    expect(paragraph.querySelectorAll('br')).toHaveLength(1);
  });

  it('shows source lines written like Markdown link definitions', () => {
    show('The treaty was signed.\n\n[S1]: Treaty.pdf\n[S2]: note.txt', [source('S1')]);
    expect(screen.getByRole('button', { name: /Open source S1/ })).toBeTruthy();
    expect(screen.getByLabelText('Answer').textContent).toContain('[S2]: note.txt');
  });

  it('still resolves ordinary reference links', () => {
    show('See [the archive][1].\n\n[1]: https://example.org/archive');
    expect(screen.getByRole('link', { name: 'the archive' }).getAttribute('href')).toBe('https://example.org/archive');
  });

  it('formats the text of a link', () => {
    show('[**Full** report](https://example.org/report)');
    const link = screen.getByRole('link', { name: 'Full report' });
    expect(link.querySelector('strong')?.textContent).toBe('Full');
  });

  it('does not nest a citation button inside a link', () => {
    show('[**Report [S1]**](https://example.org/report)', [source('S1')]);
    expect(screen.getByRole('link', { name: 'Report [S1]' }).querySelector('button')).toBeNull();
  });
});
