/**
 * The real-browser acceptance boundary for People & places: an editor extracts with a fake profile, merges a
 * same-name entity, confirms a mention, follows a timeline line to its unit; a reader sees no review buttons.
 */
import assert from 'node:assert/strict';
import { chromium } from 'playwright';
import { signedInContext } from './session.mjs';

const base = process.env.BASE_URL;
const readerCookie = process.env.READER_SESSION_COOKIE;
assert(base, 'BASE_URL is required');
assert(readerCookie, 'READER_SESSION_COOKIE is required');
const browser = await chromium.launch({ headless: true, executablePath: process.env.INFOSCRY_CHROMIUM || undefined });

async function openTab(page) {
  await page.goto(base);
  await page.waitForFunction(() => document.querySelector('#collection option[value]') !== null);
  await page.click('#tab-entities');
  await page.getByRole('heading', { name: /People & places —/ }).waitFor({ timeout: 20_000 });
}

/** Searches the list until [name] is listed [count] times. */
async function listUntil(page, name, count) {
  const deadline = Date.now() + 90_000;
  const panel = page.locator('#panel-entities');
  for (;;) {
    await panel.getByRole('button', { name: 'Search' }).click();
    try {
      await page.waitForFunction(
        ([wanted, expected]) => Array.from(document.querySelectorAll('#panel-entities .rows button')).filter((b) => b.textContent === wanted).length === expected,
        [name, count],
        { timeout: 2_000 },
      );
      return;
    } catch {
      if (Date.now() > deadline) throw new Error(`${name} was never listed ${count} times`);
    }
  }
}

try {
  const page = await (await signedInContext(browser)).newPage();
  await page.setViewportSize({ width: 1600, height: 900 });
  const errors = [];
  page.on('pageerror', (error) => errors.push(String(error)));
  await openTab(page);

  // 1. Start an extraction with the fake profile; the dialog states what is sent.
  await page.getByRole('button', { name: 'Extract people, places and events…' }).click();
  const dialog = page.getByRole('dialog');
  await dialog.getByText('2 units will be read.').waitFor({ timeout: 20_000 });
  await dialog.getByText('Send up to 2 units to Fake entities. Estimated cost: $0.00.').waitFor();
  await dialog.getByRole('button', { name: 'Start' }).click();
  await dialog.waitFor({ state: 'detached', timeout: 20_000 });
  console.log('PASS extraction-started');

  // 2. Both documents name Anna Berg: two entities until the same-name proposal is accepted.
  await listUntil(page, 'Anna Berg', 2);
  const panel = page.locator('#panel-entities');
  await panel.getByRole('button', { name: 'Review' }).click();
  await panel.getByRole('button', { name: 'Accept all for Anna Berg' }).click();
  await panel.getByRole('button', { name: 'Accept all for Anna Berg' }).waitFor({ state: 'detached', timeout: 20_000 });
  await panel.getByRole('button', { name: '← All people & places' }).click();
  await listUntil(page, 'Anna Berg', 1);
  await panel.getByText('2 mentions · 2 documents · 2 to review').waitFor({ timeout: 20_000 });
  console.log('PASS same-name-merged');

  // 3. Open Anna Berg and confirm one mention: it turns ●.
  await panel.locator('.rows button', { hasText: 'Anna Berg' }).click();
  await panel.getByRole('heading', { name: /Anna Berg/ }).waitFor({ timeout: 20_000 });
  const timeline = panel.getByRole('list', { name: 'Timeline' });
  await timeline.getByText('1986-02-28').first().waitFor();
  const reviewedBefore = await panel.locator('[aria-label="reviewed"]').count();
  await panel.getByRole('button', { name: /^Confirm: “Anna Berg met Per Ek”/ }).first().click();
  await page.waitForFunction(
    (before) => document.querySelectorAll('#panel-entities [aria-label="reviewed"]').length === before + 1,
    reviewedBefore,
    { timeout: 20_000 },
  );
  console.log('PASS mention-confirmed');

  // 4. A timeline line opens its unit in the document viewer.
  await timeline.locator('button.source').first().click();
  try {
    await page.getByText(/at the station|by the harbour/).first().waitFor({ timeout: 20_000 });
  } catch (missing) {
    console.log(`DIAG body: ${(await page.locator('body').innerText()).slice(0, 3000)}`);
    throw missing;
  }
  console.log('PASS line-opens-source');

  // 5. A reader sees the same entity and no review buttons or extraction.
  const readerContext = await browser.newContext();
  await readerContext.addCookies([{ name: 'infoscry_session', value: readerCookie, url: base, httpOnly: true, sameSite: 'Lax' }]);
  const readerPage = await readerContext.newPage();
  await readerPage.setViewportSize({ width: 1600, height: 900 });
  await openTab(readerPage);
  await listUntil(readerPage, 'Anna Berg', 1);
  const readerPanel = readerPage.locator('#panel-entities');
  assert.equal(await readerPanel.getByRole('button', { name: 'Extract people, places and events…' }).count(), 0);
  await readerPanel.locator('.rows button', { hasText: 'Anna Berg' }).click();
  await readerPanel.getByRole('list', { name: 'Timeline' }).waitFor({ timeout: 20_000 });
  assert.equal(await readerPanel.getByRole('button', { name: /^(Confirm|Reject|Correct)/ }).count(), 0);
  console.log('PASS reader-reads-only');

  assert.deepEqual(errors, [], `no page errors: ${errors.join('\n')}`);
} finally {
  await browser.close();
}
