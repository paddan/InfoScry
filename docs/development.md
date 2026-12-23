# Development

[Project overview](../README.md) · [Installation](installation.md) · [Technical reference](technical-reference.md)

## Set up the checkout

Follow [installation](installation.md) for JDK 25, Node.js/npm and the local
runtime dependencies. Work from the repository root. Gradle uses the checked-in
wrapper and builds one backend module; preserve the pinned dependencies.
The [local dependency setup](installation.md#install-local-dependencies) includes
installation commands and tool checks.
For asdf, follow [the complete setup](asdf.md) to install the plugins and the
checkout's Java version, select Node 24 and configure shims and `JAVA_HOME`.

Keep the `JAVA_HOME` selected during setup. If using asdf for JDK 25:

```bash
export JAVA_HOME="$(asdf where java)"
```

## Project layout

| Path | Purpose |
|---|---|
| `src/main/kotlin/infoscry/` | Services, HTTP routes and CLI commands |
| `src/main/resources/` | Database schema scripts, prompts and provider metadata |
| `src/test/kotlin/infoscry/` | JVM tests and acceptance harnesses |
| `src/test/resources/fixtures/` | Redistributable test documents |
| `web/src/` | Svelte reader and frontend tests |
| `web/e2e/` | Browser acceptance scripts |
| `models/embedding-model.json` | Pinned embedding artifacts and runtime settings |
| `docs/specs/` | Design contracts |
| `docs/plans/` | Implementation plans for a change |

## Build and run

```bash
./gradlew installDist
build/install/infoscry/bin/infoscry serve
```

`./server.sh start --build` rebuilds and starts the database and server in the
background, and `./server.sh stop` stops both; see
[installation](installation.md#start-and-stop-everything-with-one-command).

`installDist` installs frontend dependencies with `npm ci`, builds static assets
and packages them with the backend. Rebuild after changing the backend or UI;
a running server must be restarted to use the rebuilt application.

Install the model separately with `./gradlew embeddingModel` when testing actual
embeddings. For a disposable archive, use the same `-PdataDir` for model tasks
and `--data-dir` for the server, as shown in [installation](installation.md#use-a-separate-archive).
Create a user with `infoscry admin create-user --admin <name>` before signing in.

## Normal verification

```bash
./gradlew check
```

The normal suite builds the frontend and runs JVM and Vitest tests with fake
providers, redistributable fixtures and temporary data directories. Backend tests
start a `paradedb/paradedb` container through Testcontainers, one per test JVM,
and give every data directory a test opens its own database, so Docker or Podman
must be running. On macOS, Gradle detects the default Podman machine's API
socket when neither a Docker host nor a context is set and the standard Docker
sockets are absent. This only affects test JVMs. If the machine is stopped,
run `podman machine start` before testing.

For a custom Podman machine, set the connection explicitly in the shell that
runs Gradle (replace `my-machine` with its name):

```bash
export DOCKER_HOST="unix://$(podman machine inspect --format '{{.ConnectionInfo.PodmanSocket.Path}}' my-machine)"
export TESTCONTAINERS_RYUK_DISABLED=true
```

The normal suite excludes tests tagged `external`, `model` or `gpu`. Initial dependency installation can
require network access; tests do not need a real LLM provider.

For focused backend work, skipping the frontend build (no Node needed; tests
tagged `frontend`, which read the compiled shell, are excluded):

```bash
./gradlew test -PskipFrontend --tests infoscry.server.DocumentRoutesTest
./gradlew test -PskipFrontend            # whole backend suite
```

For frontend work, after dependencies have been installed:

```bash
cd web
npm test -- --run
npm run check
npm run build
```

or through Gradle: `./gradlew frontendTest frontendCheck`. Do not use
`-PskipFrontend` for `externalTest` or packaging; they need the compiled frontend.

Which to run: Kotlin changes use the focused or backend command; Svelte/TypeScript
changes use the frontend commands; run `./gradlew check` before reporting a
task done.

`check` runs Vitest through Gradle; run `npm run check` explicitly for
Svelte/TypeScript diagnostics.

## Hardware and browser checks

```bash
./gradlew externalTest
./gradlew gpuIntegrationTest
```

`externalTest` includes real Tesseract OCR and Chromium browser acceptance for
Collections, Search and Investigate. Browser tests use a local server, temporary archive
and local fake provider or extraction pipeline. Playwright and its Chromium
runtime must be available to run them; the acceptance harnesses report a missing
browser dependency as a failure.

Install the browser runtime using the project's pinned Playwright package,
after Gradle has installed frontend dependencies:

```bash
cd web
npx playwright install chromium
```

This downloads Chromium for acceptance tests; it is not needed to run the app.
A machine that already has a Chromium build of another revision can point the
acceptance scripts at it instead, with `INFOSCRY_CHROMIUM=/path/to/chrome`.
See [Playwright's browser setup](https://playwright.dev/docs/browsers).
Return to the repository root before running the Gradle checks.

`gpuIntegrationTest` loads the real pinned model through CoreML on the local
Mac. For another model directory:

```bash
./gradlew gpuIntegrationTest -PdataDir=/absolute/path/to/test-data
```

These gates fail rather than silently skip when their required dependencies
are unavailable. Fake browser tests do not prove real OCR/GPU behavior within
that workflow. The native macOS picker and human keyboard/screen-reader checks
remain manual gates. See [implementation status](implementation-status.md).

## Change workflow

Read [AGENTS.md](../AGENTS.md) and the relevant spec and ticket before changing
behavior. Implement the requested slice and its dependencies, preserve unrelated
changes and report conflicts between contracts explicitly.

For code changes, run meaningful failing tests first, focused passing tests
next and the applicable accumulated gate last. Documentation-only changes need
link, consistency and diff checks rather than application tests.

Use temporary test archives and fake providers for normal tests. Do not send
private documents to external endpoints as test data. Only claim GPU-dependent
behavior after a real local CoreML run.

Keep the project overview concise and put procedures and technical contracts
in these guides or the relevant spec. Update
[implementation status](implementation-status.md) with verified results and
remaining gates; plans and unchecked criteria are not completion evidence.
CI, release automation and distributable packaging are outside this project's
current scope.
