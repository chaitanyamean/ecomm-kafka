package com.example.inventory_service.controller;

import com.example.inventory_service.entity.Inventory;
import com.example.inventory_service.repository.InventoryRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
public class InventoryController {

    private static final Logger log = LoggerFactory.getLogger(InventoryController.class);

    private final InventoryRepository inventoryRepository;

    public InventoryController(InventoryRepository inventoryRepository) {
        this.inventoryRepository = inventoryRepository;
    }

    // ── Healthy endpoint: GET /inventory ─────────────────────────────────────
    @GetMapping("/inventory")
    public List<Inventory> getAllInventory() {
        log.info("Fetching all inventory items");
        return inventoryRepository.findAll();
    }

    // ── Issue 3: GET /inventory/status — always throws NullPointerException ──
    // Simulates a broken status endpoint with an unhandled NPE.
    // KubeOpsPilot "Errors" button will show EXCEPTION lines from this.
    @GetMapping("/inventory/status")
    public String getStatus() {
        log.info("Checking inventory service status...");
        try {
            // Simulate NPE: calling method on a null object
            String config = null;
            log.error("ERROR: Inventory status check failed — config is null");
            // This will throw NullPointerException
            int length = config.length();
            return "Status: " + length;
        } catch (NullPointerException e) {
            log.error("EXCEPTION: NullPointerException in /inventory/status — " +
                      "inventory config not initialised properly. {}", e.getMessage(), e);
            throw new RuntimeException("Inventory status check failed: config not initialised", e);
        }
    }

    // ── Issue 3b: GET /inventory/{id}/reserve — throws on missing product ────
    // Simulates trying to reserve a product that doesn't exist.
    @GetMapping("/inventory/{id}/reserve")
    public String reserveCheck(@PathVariable Long id) {
        log.info("Checking reserve eligibility for productId={}", id);
        Inventory item = inventoryRepository.findById(id).orElse(null);
        if (item == null) {
            log.error("ERROR: Product not found in inventory for productId={} — " +
                      "possible data inconsistency between order-service and inventory-service", id);
            throw new RuntimeException("Product not found: productId=" + id);
        }
        if (item.getQuantity() == 0) {
            log.error("ERROR: Product id={} name='{}' is out of stock", id, item.getProductName());
            throw new RuntimeException("Out of stock: " + item.getProductName());
        }
        return "Product " + item.getProductName() + " is available. Qty: " + item.getQuantity();
    }
}
