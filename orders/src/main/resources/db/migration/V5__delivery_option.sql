ALTER TABLE orders ADD COLUMN delivery_option TEXT NOT NULL DEFAULT 'STANDARD'
    CHECK (delivery_option IN ('STANDARD', 'EXPRESS'));
