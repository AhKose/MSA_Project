-- Full order cancellation: a reservation can be released once. Its rows are kept for traceability;
-- a RELEASED reservation no longer holds stock and is not counted in a product's "reserved" quantity.
ALTER TABLE reservations DROP CONSTRAINT reservations_status_check;
ALTER TABLE reservations ADD CONSTRAINT reservations_status_check CHECK (status IN ('RESERVED', 'RELEASED'));
ALTER TABLE reservations ADD COLUMN released_at TIMESTAMPTZ;
ALTER TABLE reservations ADD CONSTRAINT reservations_released_at_check
    CHECK ((status = 'RELEASED') = (released_at IS NOT NULL));
