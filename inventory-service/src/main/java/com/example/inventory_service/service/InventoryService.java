package com.example.inventory_service.service;

import com.example.inventory_service.dto.Order;
import com.example.inventory_service.entity.Inventory;
import com.example.inventory_service.repository.InventoryRepository;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Service;

import java.util.Optional;

@Service
public class InventoryService {

    private static final Logger log = LoggerFactory.getLogger(InventoryService.class);

    @Autowired
    private InventoryRepository repo;

    @Autowired
    private KafkaTemplate<String, Object> kafkaTemplate;

    // Use ConsumerRecord so OTel agent can read traceparent headers
    // and link this span to the producer span in order-service
    @KafkaListener(topics = "order-created", groupId = "inventory-group")
    public void reserveInventory(ConsumerRecord<String, Order> record) {
        Order order = record.value();
        log.info("Received order-created for order: {}, productId={}, quantity={}",
                order.getId(), order.getProductId(), order.getQuantity());

        Optional<Inventory> inventoryOpt = repo.findById(order.getProductId());

        if (inventoryOpt.isEmpty() || inventoryOpt.get().getQuantity() < order.getQuantity()) {
            log.warn("Inventory not available for order: {}", order.getId());
            kafkaTemplate.send("inventory-failed", order);
            return;
        }

        Inventory inventory = inventoryOpt.get();
        inventory.setQuantity(inventory.getQuantity() - order.getQuantity());
        repo.save(inventory);
        kafkaTemplate.send("inventory-reserved", order);
        log.info("Inventory reserved for order: {}", order.getId());
    }

    @KafkaListener(topics = "payment-failed", groupId = "inventory-group")
    public void releaseInventory(ConsumerRecord<String, Order> record) {
        Order order = record.value();
        log.info("Releasing inventory for order: {}", order.getId());
        Inventory inventory = repo.findById(order.getProductId()).get();
        inventory.setQuantity(inventory.getQuantity() + order.getQuantity());
        repo.save(inventory);
        kafkaTemplate.send("inventory-released", order);
    }
}
