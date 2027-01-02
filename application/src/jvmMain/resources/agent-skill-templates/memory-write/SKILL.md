---
name: memory-write
description: Save lasting facts and decisions from completed work with evidence from the original source.
---

Use on request or as part of an agreed wrap-up. Do not write automatically on each turn or after compaction.

1. Pick what will help in another task: a decision and its reason, a constraint, or a verified result. Find the original source and an exact quote. A compaction summary or an answer from `grz_agent_query_context` can point to a source, but is not the source. If you cannot check the original, skip the candidate.
2. Find existing Entities and check their active Assertions. Use `memory_frame_definition_search` with `name` for a known name, or with a short `context` describing the relation and roles when the name is unknown. Compare the descriptions and roles before reusing an ID; a close match is not enough. Reuse a Frame when it has the same content. Supply original text or an existing Source ID, an exact `anchor.quote`, and a source reference when known.
3. Choose the write:
   - Same assertion from the same passage already stored: skip.
   - New fact or independent evidence: `memory_assertion_record`. Disagreement alone does not replace an earlier record.
   - Correction of the same statement: `memory_assertion_change` with `action: revise`, the old Assertion ID, and a replacement with its evidence.
   - Withdrawal without replacement: `memory_assertion_change` with `action: retract` and the target Assertion ID. Attach a quote if the source withdrew its statement; do not invent one for a requested removal from the current view.
4. A `duplicate` result means nothing was written. Check `record_type` and `existing_id`. Use the existing Source, Frame definition, or Frame ID if it is the one you meant. For an Entity, reuse its ID only if it is the same object; otherwise choose a distinct canonical name. Do not repeat a duplicate Assertion or treat a rejected correction as applied.
5. Report what you saved, changed, or skipped. If the target is unclear, ask. Do not use Undo for ordinary memory updates.
