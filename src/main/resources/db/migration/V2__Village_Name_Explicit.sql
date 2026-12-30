-- Distinguishes names set with /village name from generated fallback names.
-- Existing rows default to false so WorldGuard-derived names can apply until
-- a player sets an explicit name. Table prefix is preserved for shared databases.

ALTER TABLE ${tablePrefix}villages ADD COLUMN name_explicit BOOLEAN DEFAULT FALSE;
