-- Keep existing vectors and the active-item coverage used by explicit reindexing.
-- A normal write now inserts an already-indexed item in the publication transaction.
DROP TRIGGER semantic_memory_search_publish_assertion ON semantic_memory_assertions;
DROP FUNCTION semantic_memory_search_publish_assertion();
DROP TRIGGER semantic_memory_search_follow_assertion_change ON semantic_memory_assertion_changes;
DROP FUNCTION semantic_memory_search_follow_assertion_change();

ALTER TABLE semantic_memory_assertion_search_items ALTER COLUMN indexed_generation DROP DEFAULT;
ALTER INDEX idx_semantic_assertion_search_pending RENAME TO idx_semantic_assertion_search_coverage;
