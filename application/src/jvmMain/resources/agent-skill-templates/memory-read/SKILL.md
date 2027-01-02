---
name: memory-read
description: Find prior decisions, constraints, or evidence needed for the current task.
---

Use this when the task needs past context. Read the current project's memory; do not write.

- **Frame ID known:** Use `memory_frame_get` directly. Set `include_quotes: true` only when you need an exact quote or a Source reference.
- **Exact role value known:** Use `memory_frame_search` with `exact`, for example `{"exact":{"filters":[{"value":{"integer":8765}}]}}`. Add `role_id` only if you know it; otherwise the value can match any role.
- **Entity ID known:** Call `memory_assertion_list`. Otherwise, use `memory_entity_search` with the full name or alias of the person, system, or object. Search for `car`, not `wash` or `ticket`; look for those in the car's Assertions. If the search misses, is ambiguous, or returns `has_more`, try another name or ask for clarification.
- **Text to enrich:** Pass the relevant fragment as `context` to `memory_frame_search`, for example “Atlas staging: connection parameters and deployment restrictions”. Use a short fragment, not the whole conversation. Pick useful Frame cards; verify details with `memory_frame_get` at the returned revision. If the index is incomplete, use exact lookups where possible before treating a miss as absence. Do not initiate reindexing unless asked.
- **Only a clue from a source:** If `memory_assertion_search` is available, use a short phrase to find related active Assertions. Check their exact quotes before choosing an Entity or reporting a fact. A close match is not proof, and an incomplete index can miss relevant records.
- **Keep one snapshot:** Pass the returned `revision` to later exact reads for the same view, such as `memory_frame_get`. Searches by meaning always read the latest revision and do not accept `revision` or `known_at`. For a past view, use exact reads at the requested revision or time. Follow `next_cursor` only when you need more results.
- **Return context:** Give the relevant facts. Include exact quotes and Source references when they help verify a claim. Several quotes about the same event are not several events. Report conflicts and gaps instead of guessing. Stop when you have what the task needs.
