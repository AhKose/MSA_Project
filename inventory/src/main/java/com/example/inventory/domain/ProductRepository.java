package com.example.inventory.domain;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class ProductRepository {

    /** "reserved" counts only reservations that are still held; released reservations are kept as history. */
    private static final String SELECT_PRODUCTS = """
            SELECT p.sku, p.name, p.description, p.image_url, p.image_alt, p.available,
                   COALESCE(SUM(ri.quantity) FILTER (WHERE r.status = 'RESERVED'), 0) AS reserved
            FROM products p
              LEFT JOIN reservation_items ri ON ri.sku = p.sku
              LEFT JOIN reservations r ON r.order_id = ri.order_id
            """;

    private final JdbcClient jdbc;

    public ProductRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public List<Product> findAll() {
        return jdbc.sql(SELECT_PRODUCTS + " GROUP BY p.sku ORDER BY p.sku")
                .query(ProductRepository::map)
                .list();
    }

    public Optional<Product> findBySku(String sku) {
        return jdbc.sql(SELECT_PRODUCTS + " WHERE p.sku = ? GROUP BY p.sku")
                .param(sku)
                .query(ProductRepository::map)
                .optional();
    }

    /**
     * Creates products or updates existing ones (used by the demo-data loader).
     * Name and available quantity are always set. Description and image fields are only changed when given,
     * so older clients that send only {@code sku, name, available} keep the catalog content intact.
     */
    @Transactional
    public void upsert(List<StockLevel> levels) {
        for (StockLevel level : levels) {
            jdbc.sql("""
                            INSERT INTO products (sku, name, description, image_url, image_alt, available, updated_at)
                            VALUES (?, ?, COALESCE(?, ''), ?, ?, ?, now())
                            ON CONFLICT (sku) DO UPDATE
                              SET name = EXCLUDED.name,
                                  description = COALESCE(?, products.description),
                                  image_url = COALESCE(?, products.image_url),
                                  image_alt = COALESCE(?, products.image_alt),
                                  available = EXCLUDED.available,
                                  updated_at = now()""")
                    .params(level.sku(), level.name(), level.description(), level.imageUrl(), level.imageAlt(),
                            level.available(), level.description(), level.imageUrl(), level.imageAlt())
                    .update();
        }
    }

    private static Product map(ResultSet rs, int rowNum) throws SQLException {
        return new Product(rs.getString("sku"), rs.getString("name"), rs.getString("description"),
                rs.getString("image_url"), rs.getString("image_alt"), rs.getInt("available"), rs.getInt("reserved"));
    }

    /** Optional fields may be null (meaning: leave unchanged). */
    public record StockLevel(String sku, String name, int available, String description, String imageUrl,
                             String imageAlt) {

        public StockLevel(String sku, String name, int available) {
            this(sku, name, available, null, null, null);
        }
    }
}
