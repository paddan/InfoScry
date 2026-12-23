<script lang="ts">
  import { Marked, type Token, type MarkedToken } from 'marked';
  import type { AskEvidence } from './api';
  import { evidenceSourceLabel } from './evidenceLabel';

  export let text: string;
  export let allowBareIds = false;
  const bracketed = /(\[S\d+\])/g;
  const prose = /(\[S\d+\]|(?<![\p{L}\p{N}_])S\d+(?![\p{L}\p{N}_]))/gu;
  export let label: string | undefined = undefined;
  export let evidence: AskEvidence[];
  export let onOpenSource: (source: AskEvidence) => void | Promise<void>;

  // Line breaks in an answer are the model's own, so they are kept. A line such as `[S1]: note.txt`
  // names a source and must be shown; Markdown would read it as a link definition and hide it.
  const marked = new Marked({
    breaks: true,
    tokenizer: { def: (src) => (/^ {0,3}\[S\d+\]:/.test(src) ? undefined : false) },
  });

  // Only lex the response. Svelte escapes model text, including raw HTML.
  function parse(value: string): Token[] {
    try {
      return marked.lexer(value);
    } catch {
      return [{ type: 'text', text: value, raw: value }];
    }
  }

  $: tokens = parse(text);
  $: sources = new Map(evidence.map((item) => [item.id, item]));
</script>

{#snippet citation(source: AskEvidence, marker: string)}
  <button type="button" class="citation" title={evidenceSourceLabel(source)}
    aria-label={`Open source ${source.id}, ${evidenceSourceLabel(source)}`}
    onclick={() => onOpenSource(source)}>{marker}</button>
{/snippet}

<!-- Inside a link a source marker stays plain text: a button cannot be nested in a link. -->
{#snippet content(items: Token[], inLink = false)}
  {#each items as item}
    {@const token = item as MarkedToken}
    {#if token.type === 'text' && !token.tokens}
      {#each token.text.split(allowBareIds ? prose : bracketed) as piece, index}
        {@const source = index % 2 && !inLink ? sources.get(piece.startsWith('[') ? piece.slice(1, -1) : piece) : undefined}
        {#if source}
          {@render citation(source, piece)}
        {:else}{piece}{/if}
      {/each}
    {:else if token.type === 'paragraph'}
      <p>{@render content(token.tokens)}</p>
    {:else if token.type === 'heading'}
      <svelte:element this={`h${Math.min(6, token.depth + 2)}`}>{@render content(token.tokens)}</svelte:element>
    {:else if token.type === 'strong'}
      <strong>{@render content(token.tokens, inLink)}</strong>
    {:else if token.type === 'em'}
      <em>{@render content(token.tokens, inLink)}</em>
    {:else if token.type === 'del'}
      <del>{@render content(token.tokens, inLink)}</del>
    {:else if token.type === 'blockquote'}
      <blockquote>{@render content(token.tokens)}</blockquote>
    {:else if token.type === 'list'}
      <svelte:element this={token.ordered ? 'ol' : 'ul'} start={token.start || undefined}>
        {#each token.items as entry}<li>{@render content(entry.tokens)}</li>{/each}
      </svelte:element>
    {:else if token.type === 'checkbox'}
      <input type="checkbox" disabled checked={token.checked} />
    {:else if token.type === 'table'}
      <div class="table-wrap">
        <table>
          <thead><tr>{#each token.header as cell}<th>{@render content(cell.tokens)}</th>{/each}</tr></thead>
          <tbody>
            {#each token.rows as row}
              <tr>{#each row as cell}<td>{@render content(cell.tokens)}</td>{/each}</tr>
            {/each}
          </tbody>
        </table>
      </div>
    {:else if token.type === 'code'}
      <pre><code>{token.text}</code></pre>
    {:else if token.type === 'codespan'}
      <code>{token.text}</code>
    {:else if token.type === 'br'}
      <br />
    {:else if token.type === 'hr'}
      <hr />
    {:else if token.type === 'link' && /^S\d+$/.test(token.text)}
      {@const source = sources.get(token.text)}
      {#if source}{@render citation(source, `[${source.id}]`)}{:else}[{token.text}]{/if}
    {:else if token.type === 'link' && /^https?:\/\//i.test(token.href)}
      <a href={token.href} target="_blank" rel="noopener noreferrer">{@render content(token.tokens, true)}</a>
    {:else if token.type === 'text' && token.tokens}
      {@render content(token.tokens)}
    {:else if 'text' in token}
      {token.text}
    {/if}
  {/each}
{/snippet}

<div class="answer" aria-label={label}>{@render content(tokens)}</div>

<style>
  .answer { line-height: 1.6; overflow-wrap: anywhere; margin-top: 0.35rem; }
  .answer :global(:is(h3, h4, h5, h6)) { margin: 1em 0 0.35em; font-size: 1.08em; }
  .answer :global(ul), .answer :global(ol) { padding-left: 1.5rem; }
  p, blockquote, pre, .table-wrap { margin: 0.55rem 0; }
  blockquote { padding-left: 1rem; border-left: 3px solid #82735d; color: #c3c9c7; }
  code { background: #101214; border-radius: 0.25rem; padding: 0.1em 0.25em; }
  pre, .table-wrap { overflow-x: auto; }
  pre { background: #101214; padding: 0.75rem; }
  table { border-collapse: collapse; }
  th, td { border: 1px solid #45494b; padding: 0.35rem 0.65rem; text-align: left; }
  th { background: #272b2c; }
  a, .citation { color: #d9bd92; text-decoration: underline; }
  .citation { background: transparent; border: 0; cursor: pointer; font: inherit; padding: 0; }
</style>
