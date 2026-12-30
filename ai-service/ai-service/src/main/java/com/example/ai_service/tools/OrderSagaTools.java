package com.example.ai_service.tools;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Tools exposed to the LLM via Spring AI's @Tool annotation.
 *
 * Both datasources use plain JdbcTemplate — no JPA — to avoid any
 * ambiguity about which DataSource Spring Boot auto-config picks up.
 *
 * All methods are READ-ONLY — the LLM can query data but never modify it.
 */
@Component
public class OrderSagaTools {

    private final JdbcTemplate ordersJdbcTemplate;
    private final JdbcTemplate inventoryJdbcTemplate;

    public OrderSagaTools(
            @Qualifier("ordersJdbcTemplate") JdbcTemplate ordersJdbcTemplate,
            @Qualifier("inventoryJdbcTemplate") JdbcTemplate inventoryJdbcTemplate) {
        this.ordersJdbcTemplate = ordersJdbcTemplate;
        this.inventoryJdbcTemplate = inventoryJdbcTemplate;
    }

    // ── Tool 1: Get status of a specific order ────────────────────────────────

    @Tool(description = """
            Get the current status and details of a specific order by its ID.
            Returns the order's product name, quantity, and status
            (PENDING, COMPLETED, or CANCELLED).
            Use this when the user asks about a specific order number.
            """)
    public String getOrderStatus(Long orderId) {
        List<String> results = ordersJdbcTemplate.query(
                "SELECT id, product_name, quantity, status, cancel_reason FROM orders WHERE id = ?",
                (rs, rowNum) -> {
                    String base = String.format(
                            "Order #%d | Product: %s | Quantity: %d | Status: %s",
                            rs.getLong("id"),
                            rs.getString("product_name"),
                            rs.getInt("quantity"),
                            rs.getString("status"));
                    String reason = rs.getString("cancel_reason");
                    return (reason != null && !reason.isBlank())
                            ? base + " | Cancel reason: \"" + reason + "\""
                            : base;
                },
                orderId);

        return results.isEmpty() ? "Order #" + orderId + " not found." : results.get(0);
    }

    // ── Tool 2: Check inventory level for a product ───────────────────────────

    @Tool(description = """
            Check the current inventory (stock) level for a product by name.
            Returns the product name and how many units are currently available.
            Use this when the user asks about stock, inventory, or availability.
            """)
    public String checkInventory(String productName) {
        List<String> results = inventoryJdbcTemplate.query(
                "SELECT product_name, quantity FROM inventory WHERE LOWER(product_name) LIKE LOWER(?)",
                (rs, rowNum) -> String.format(
                        "Product: %s | Stock: %d units",
                        rs.getString("product_name"),
                        rs.getInt("quantity")),
                "%" + productName + "%");

        return results.isEmpty()
                ? "No product found matching: " + productName
                : String.join("\n", results);
    }

    // ── Tool 3: List recent orders ────────────────────────────────────────────

    @Tool(description = """
            List the most recent orders, up to a maximum number specified by the caller.
            Returns each order's ID, product, quantity, and status.
            Use this when the user asks to see recent orders, latest orders, or order history.
            If the user doesn't specify a count, default to 5.
            """)
    public String listRecentOrders(int limit) {
        int safeLimit = Math.min(limit, 20);
        List<String> orders = ordersJdbcTemplate.query(
                "SELECT id, product_name, quantity, status FROM orders ORDER BY id DESC LIMIT ?",
                (rs, rowNum) -> String.format(
                        "Order #%d | %s x%d | Status: %s",
                        rs.getLong("id"),
                        rs.getString("product_name"),
                        rs.getInt("quantity"),
                        rs.getString("status")),
                safeLimit);

        return orders.isEmpty()
                ? "No orders found."
                : "Recent orders:\n" + String.join("\n", orders);
    }

    // ── Tool 4: Get all orders by status ─────────────────────────────────────

    @Tool(description = """
            Get all orders that have a specific status.
            Valid status values are: PENDING, COMPLETED, CANCELLED.
            Use this when the user asks to see all completed orders,
            all cancelled orders, or all pending orders.
            """)
    public String getOrdersByStatus(String status) {
        String upperStatus = status.toUpperCase();
        List<String> orders = ordersJdbcTemplate.query(
                "SELECT id, product_name, quantity FROM orders WHERE status = ?",
                (rs, rowNum) -> String.format(
                        "Order #%d | %s x%d",
                        rs.getLong("id"),
                        rs.getString("product_name"),
                        rs.getInt("quantity")),
                upperStatus);

        return orders.isEmpty()
                ? "No orders with status: " + upperStatus
                : String.format("Orders with status %s (%d total):\n%s",
                        upperStatus, orders.size(), String.join("\n", orders));
    }

    // ── Tool 5: List all inventory ────────────────────────────────────────────

    @Tool(description = """
            List all products currently in inventory with their stock levels.
            Use this when the user asks to see all products, full inventory,
            or what products are available.
            """)
    public String listAllInventory() {
        List<String> results = inventoryJdbcTemplate.query(
                "SELECT product_name, quantity FROM inventory ORDER BY product_name",
                (rs, rowNum) -> String.format(
                        "%s — %d units",
                        rs.getString("product_name"),
                        rs.getInt("quantity")));

        return results.isEmpty()
                ? "Inventory is empty."
                : "Current inventory:\n" + String.join("\n", results);
    }

    // ── Tool 6: Get cancelled orders with customer-written reasons ────────────

    @Tool(description = """
            Get all cancelled orders that have a customer-provided cancellation reason.
            Returns each order's ID, product name, quantity, and the exact reason
            the customer typed when cancelling (e.g. "item broken", "wrong item",
            "product not working", "damaged on arrival").
            Use this when the user asks about:
            - why orders were cancelled
            - orders cancelled due to item problems, broken items, wrong items
            - grouping or analysing cancellation reasons
            - any question involving cancel reason, return reason, or complaint
            The LLM should read all the free-text reasons and group them semantically —
            "item broken" and "product not working" belong to the same category even
            though the words are different.
            """)
    public String getCancelledOrdersWithReasons() {
        List<String> results = ordersJdbcTemplate.query(
                """
                SELECT id, product_name, quantity, cancel_reason
                FROM orders
                WHERE status = 'CANCELLED'
                  AND cancel_reason IS NOT NULL
                  AND cancel_reason <> ''
                ORDER BY id DESC
                """,
                (rs, rowNum) -> String.format(
                        "Order #%d | %s x%d | Reason: \"%s\"",
                        rs.getLong("id"),
                        rs.getString("product_name"),
                        rs.getInt("quantity"),
                        rs.getString("cancel_reason")));

        return results.isEmpty()
                ? "No cancelled orders with customer-provided reasons found."
                : "Cancelled orders with reasons:\n" + String.join("\n", results);
    }
}
