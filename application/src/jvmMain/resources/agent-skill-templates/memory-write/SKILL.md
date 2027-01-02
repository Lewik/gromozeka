---
name: memory-write
description: Save lasting facts and decisions from completed work with evidence from the original source. Correct or retract existing Assertions when needed.
---

Use on request or as part of an agreed wrap-up. Do not write automatically on each turn or after compaction.

1. Pick what will help in another task: a decision and its reason, a constraint, or a verified result. For a new or corrected Assertion, find the original Source and an exact excerpt. A compaction summary or an answer from `grz_agent_query_context` can point to a Source, but is not the Source. If you cannot check the original, do not record or revise the Assertion.
2. Find existing Entities and check their active Assertions. With `memory_frame_definition_search`, try `name` if you know it. If the name is unknown or exact lookup finds no suitable definition, pass a short `context` describing the relation and roles. Compare descriptions and roles before reusing an ID; a close match is not enough. If `index_complete` is false, do not create a definition just because context search missed it. Reuse a Frame when it has the same content.
3. Choose the write:
   - Same assertion from the same passage already stored: skip.
   - New fact or independent evidence: `memory_assertion_record`. Disagreement alone does not replace an earlier record.
   - Correction of the same statement: `memory_assertion_change` with `action: revise`, the old Assertion ID, and a replacement with its evidence.
   - Withdrawal without replacement: `memory_assertion_change` with `action: retract` and the target Assertion ID. Evidence is optional. Cite the Source's withdrawal if you have it; do not invent a quote for a requested removal from the current view.
4. When supplying evidence, pass the original text or an existing Source ID, and a Source reference when known. Use `anchor.quote` if the exact excerpt occurs once in the Source. If it repeats, pass `anchor.start_offset` (inclusive) and `anchor.end_offset` (exclusive), both zero-based UTF-16 offsets in the original text.
5. A `duplicate` result means nothing was written. Check `record_type` and `existing_id`. Use the existing Source, Frame definition, or Frame ID if it is the one you meant. For an Entity, reuse its ID only if it is the same object; otherwise choose a distinct canonical name. Do not repeat a duplicate Assertion or treat a rejected correction as applied.
6. Report what you saved, changed, or skipped. If the target is unclear, ask. Do not use Undo for ordinary memory updates.
