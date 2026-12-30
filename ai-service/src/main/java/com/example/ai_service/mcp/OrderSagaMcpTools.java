package com.example.ai_service.mcp;

import org.springframework.ai.mcp.annotation.McpTool;
import org.springframework.ai.mcp.annotation.McpToolParam;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * MCP Server tools — exposed over the MCP protocol via @McpTool.
 *
 * ANY MCP-compatible client (Claude Desktop, Cursor IDE, another Spring AI app)
 * can discover and call these tools over HTTP at POST /mcp — not just our ChatClient.
 *
 * Teaching point:
 *   @Tool     → local, in-process, only your app can call it
 *   @McpTool  → published over the network via MCP protocol, any client can call it
 */
@Service
public class OrderSagaMcpTools {

    private final JdbcTemplate ordersJdbcTemplate;
    private final JdbcTemplate inventoryJdbcTemplate;

    public OrderSagaMcpTools(
            @Qualifier("ordersJdbcTemplate") JdbcTemplate ordersJdbcTemplate,
            @Qualifier("inventoryJdbcTemplate") JdbcTemplate inventoryJdbcTemplate) {
        this.ordersJdbcTemplate = ordersJdbcTemplate;
        this.inventoryJdbcTemplate = inventoryJdbcTemplate;
    }

    @McpTool(description = "Get the status and details of a specific order by its ID")
    public String getOrderStatus(
            @McpToolParam(description = "The order ID to look up", required = true) Long orderId) {

        List<String> results = ordersJdbcTemplate.query(
                "SELECT id, product_name, quantity, status, cancel_reason FROM orders WHERE id = ?",
                (rs, rowNum) -> {
                    String base = String.format(
                            "Order #%d | Product: %s | Qty: %d | Status: %s",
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

    @McpTool(description = "Check current stock level for a product by name")
    public String checkInventory(
            @McpToolParam(description = "Product name or partial name to search for", required = true) String productName) {

        List<String> results = inventoryJdbcTemplate.query(
                "SELECT product_name, quantity FROM inventory WHERE LOWER(product_name) LIKE LOWER(?)",
                (rs, rowNum) -> String.format("%s — %d units in stock",
                        rs.getString("product_name"),
                        rs.getInt("quantity")),
                "%" + productName + "%");

        return results.isEmpty()
                ? "No product found matching: " + productName
                : String.join("\n", results);
    }

    @McpTool(description = "List the most recent N orders with their status")
    public String listRecentOrders(
            @McpToolParam(description = "Number of recent orders to return (max 20)", required = true) int limit) {

        List<String> orders = ordersJdbcTemplate.query(
                "SELECT id, product_name, quantity, status FROM orders ORDER BY id DESC LIMIT ?",
                (rs, rowNum) -> String.format("Order #%d | %s x%d | %s",
                        rs.getLong("id"),
                        rs.getString("product_name"),
                        rs.getInt("quantity"),
                        rs.getString("status")),
                Math.min(limit, 20));

        return orders.isEmpty() ? "No orders found."
                : "Recent orders:\n" + String.join("\n", orders);
    }

    @McpTool(description = "Get all cancelled orders with the customer-provided cancellation reason")
    public String getCancelledOrdersWithReasons() {
        List<String> results = ordersJdbcTemplate.query(
                """
                SELECT id, product_name, quantity, cancel_reason
                FROM orders
                WHERE status = 'CANCELLED'
                  AND cancel_reason IS NOT NULL AND cancel_reason <> ''
                ORDER BY id DESC
                """,
                (rs, rowNum) -> String.format("Order #%d | %s x%d | Reason: \"%s\"",
                        rs.getLong("id"),
                        rs.getString("product_name"),
                        rs.getInt("quantity"),
                        rs.getString("cancel_reason")));

        return results.isEmpty()
                ? "No cancelled orders with reasons found."
                : "Cancelled orders with reasons:\n" + String.join("\n", results);
    }

    @McpTool(description = "List all products in inventory with current stock levels")
    public String listAllInventory() {
        List<String> results = inventoryJdbcTemplate.query(
                "SELECT product_name, quantity FROM inventory ORDER BY product_name",
                (rs, rowNum) -> String.format("%s — %d units",
                        rs.getString("product_name"),
                        rs.getInt("quantity")));

        return results.isEmpty() ? "Inventory is empty."
                : "Current inventory:\n" + String.join("\n", results);
    }
}
