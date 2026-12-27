-- Why the assigned mechanic released a job (the reasons the mechanic app offers), and an optional
-- short note. Written on the same history row as the release itself; null for a release with no
-- reason (older apps, the no-show sweep) and for every other transition.
ALTER TABLE sos_status_history
    ADD COLUMN release_reason varchar(32),
    ADD COLUMN release_note   varchar(200);
