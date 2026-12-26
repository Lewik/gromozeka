---
name: memory-read
description: Find prior decisions, constraints, or evidence needed for the current task.
---

Use this when the task needs past context. Read the current project's memory; do not write.

- **Entity ID known:** Call `memory_assertion_list`. Otherwise, use `memory_entity_search` with the name or alias of the person, system, or object. Search for `car`, not `wash` or `ticket`; look for those in the car's Assertions. Try another name only if the first search misses or is ambiguous.
- **Several subjects:** Look up each one you need. Keep the same bank revision for one view. If asked about the past, use the requested snapshot separately. Follow `next_cursor` only if you still need evidence.
- **Return context:** Give the relevant facts with exact quotes and source references when available. Several quotes about the same event are not several events. Report conflicts and gaps instead of guessing. Stop when you have what the task needs.
