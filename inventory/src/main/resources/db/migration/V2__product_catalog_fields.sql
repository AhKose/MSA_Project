-- Catalog content for the storefront. Inventory owns the product record; image files are static assets
-- served by the web layer, referenced here by path.
ALTER TABLE products ADD COLUMN description TEXT NOT NULL DEFAULT '';
ALTER TABLE products ADD COLUMN image_url   TEXT;
ALTER TABLE products ADD COLUMN image_alt   TEXT;
