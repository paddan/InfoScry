# Issue tracker: GitHub

Issues live in `paddan/InfoScry`; use `gh issue create|view --comments|list|comment|edit|close`.
"Publish to the issue tracker" means create an issue. PRs are not a triage surface.

## Wayfinding (`/wayfinder`)

- **Map**: one issue labelled `wayfinder:map` (Notes / Decisions-so-far / Fog).
- **Child**: a sub-issue of the map (fallback: task list in the map and `Part of #<map>`),
  labelled `wayfinder:<research|prototype|grilling|task>`.
- **Blocking**: native dependencies,
  `gh api --method POST repos/<owner>/<repo>/issues/<child>/dependencies/blocked_by -F issue_id=<blocker database id>`
  (`gh api repos/<owner>/<repo>/issues/<n> --jq .id`); fallback: `Blocked by: #<n>` line.
- **Frontier**: first open, unassigned child in map order with no open blocker.
- **Claim**: `gh issue edit <n> --add-assignee @me` first.
- **Resolve**: comment the answer, close, then add a pointer to the map's Decisions-so-far.
