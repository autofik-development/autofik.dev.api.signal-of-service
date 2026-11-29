-- The skill tags a mechanic needs one of to be offered this ticket, as the admin service group
-- returned them at create time. Stored so reconnect re-sends and visibility checks (which only have
-- the ticket row) match the same set the first broadcast used.
-- match_all_skills: the group (e.g. "Other") is open to any mechanic with at least one skill tag.
ALTER TABLE sos_request
    ADD COLUMN required_skill_tags text[]  NOT NULL DEFAULT '{}',
    ADD COLUMN match_all_skills    boolean NOT NULL DEFAULT false;

-- Tickets that predate this column matched on the single problem_type key; keep that.
UPDATE sos_request SET required_skill_tags = ARRAY[problem_type];
