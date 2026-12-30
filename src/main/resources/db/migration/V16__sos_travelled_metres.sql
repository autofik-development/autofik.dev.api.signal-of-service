-- Metres the assigned mechanic has driven toward the customer, summed from their location pings
-- while the ticket is ON_THE_WAY (see SosRequestRepository.addTravelled). Approximate by design.
ALTER TABLE sos_request
    ADD COLUMN travelled_m bigint NOT NULL DEFAULT 0;
