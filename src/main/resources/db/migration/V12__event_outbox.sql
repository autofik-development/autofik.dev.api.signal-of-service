-- Transactional outbox for SOS Kafka events. With sos.outbox.write-enabled on, SosEventProducer
-- inserts a row in the same transaction as the change (or in its own short one when the caller has
-- none), and OutboxRelay sends the rows in id order under a ShedLock lock. payload is the exact
-- JSON the producer's serializer would send, kept as TEXT (JSONB would reorder keys). Sent rows
-- are deleted after 3 days, dead ones after 30, so the table stays small. Additive: older pods
-- never read or write it.
CREATE TABLE event_outbox (
    id         BIGSERIAL    PRIMARY KEY,
    event_id   UUID         NOT NULL UNIQUE,
    topic      VARCHAR(100) NOT NULL,
    msg_key    VARCHAR(100),
    payload    TEXT         NOT NULL,
    created_at TIMESTAMP(6) NOT NULL,
    sent_at    TIMESTAMP(6),
    dead_at    TIMESTAMP(6),
    attempts   INTEGER      NOT NULL DEFAULT 0,
    last_error VARCHAR(300)
);

-- The relay's query: rows still to send, in id order.
CREATE INDEX idx_event_outbox_pending ON event_outbox (id) WHERE sent_at IS NULL AND dead_at IS NULL;
-- The nightly cleanup's query: sent rows by age.
CREATE INDEX idx_event_outbox_sent ON event_outbox (sent_at) WHERE sent_at IS NOT NULL;
