package com.lis.astm.server.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.lis.astm.model.AstmMessage;
import com.lis.astm.server.core.ASTMServer;
import com.lis.astm.server.core.InstrumentConnectionHandler;
import com.lis.astm.server.messaging.OrderStatusPublisher;
import com.lis.astm.server.model.OrderMessage;
import com.lis.astm.server.repository.OrderMessageRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import javax.annotation.PostConstruct;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;

/**
 * Service for managing the persistence and processing of outgoing order messages.
 * This rewritten version works with the non-blocking InstrumentConnectionHandler.
 */
@Slf4j
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = "lis.messaging.enabled", havingValue = "true")
public class OrderMessageService implements InstrumentConnectionHandler.OrderOutcomeListener {

    private final OrderMessageRepository repository;
    private final ASTMServer astmServer;
    private final ObjectMapper objectMapper;
    private final OrderStatusPublisher orderStatusPublisher;

    @Value("${lis.messaging.retry.batch-size:20}")
    private int retryBatchSize;

    @Value("${lis.messaging.retry.max-attempts:5}")
    private int maxRetryAttempts;

    @Value("${lis.messaging.retry.connection-delay-minutes:5}")
    private long connectionRetryDelayMinutes;

    /** How long an order that answers an analyzer query may still be sent; 0 = no limit. */
    @Value("${lis.messaging.retry.query-answer-validity-seconds:120}")
    private long queryAnswerValiditySeconds;

    /** Zone of the date-times in the order JSON of the LIS; empty = send them unchanged. */
    @Value("${lis.messaging.order-time-zone:}")
    private String orderTimeZone;

    private OrderSendPolicy sendPolicy = new OrderSendPolicy(120, null, ZoneId.systemDefault());

    @PostConstruct
    void initSendPolicy() {
        sendPolicy = new OrderSendPolicy(queryAnswerValiditySeconds, orderTimeZone, ZoneId.systemDefault());
        log.info("Order send policy: query answers valid for {} s, order times from zone '{}' to {}",
                queryAnswerValiditySeconds, orderTimeZone, ZoneId.systemDefault());
    }

    /** For tests. */
    void setSendPolicy(OrderSendPolicy sendPolicy) {
        this.sendPolicy = sendPolicy;
    }

    /**
     * Saves a new order message from the queue to the database with a PENDING status.
     * This is the first step, ensuring the order is never lost.
     */
    public OrderMessage saveOrderMessage(String jsonMessage, String instrumentName) {
        return saveOrderMessage(jsonMessage, instrumentName, null);
    }

    /** True when an order with this MessageId (the AMQP message-id of the LIS) is already stored. */
    public boolean isAlreadyStored(String messageId) {
        return repository.findByMessageId(messageId).isPresent();
    }

    /**
     * @param amqpMessageId the AMQP message-id of the order, used as its MessageId; a UUID is
     *                      generated when the publisher sent none
     */
    public OrderMessage saveOrderMessage(String jsonMessage, String instrumentName, String amqpMessageId) {
        try {
            String messageId = amqpMessageId != null && !amqpMessageId.trim().isEmpty()
                    ? amqpMessageId.trim() : UUID.randomUUID().toString();
            LocalDateTime now = LocalDateTime.now();
            OrderMessage orderMessage = OrderMessage.builder()
                    .messageId(messageId)
                    .instrumentName(instrumentName)
                    .messageContent(jsonMessage)
                    .status(OrderMessage.Status.PENDING)
                    .retryCount(0)
                    .maxRetryAttempts(maxRetryAttempts)
                    .createdAt(now)
                    .updatedAt(now)
                    .build();
            
            OrderMessage saved = repository.save(orderMessage);
            log.info("Saved order message {} for instrument '{}' to database.", messageId, instrumentName);
            return saved;
        } catch (Exception e) {
            log.error("Failed to save order message to database for instrument '{}'", instrumentName, e);
            throw new RuntimeException("Failed to save order message", e);
        }
    }

    /**
     * Marks a processed order as successful in the database.
     */
    public void markAsSuccess(Long messageId) {
        repository.findById(messageId).ifPresent(msg -> {
            msg.markSuccess();
            repository.update(msg);
        });
    }

    public boolean markAsProcessing(Long messageId){
        return repository.markAsProcessing(messageId);
    }

    /**
     * Attempts to process a PENDING order message from the database.
     * It finds the instrument's connection handler and queues the message for sending.
     * @param messageId The database ID of the order message.
     * @return True if the message was successfully queued, false otherwise.
     */
    public boolean processOrderMessage(Long messageId) {
       
        OrderMessage orderMessage = repository.findById(messageId).orElse(null);
       
        if (orderMessage == null) {
            log.error("Cannot process message ID {}: not found.", messageId);
            return false;
        }

        if (orderMessage.getRetryCount() >= orderMessage.getMaxRetryAttempts()) {
        orderMessage.markFailed("Max retries reached on last attempt.");
        repository.update(orderMessage);
        orderStatusPublisher.publish(orderMessage, "FAILED", orderMessage.getErrorMessage());
        log.error("Order message {} has been marked as FAILED after {} attempts.",
                  orderMessage.getId(), orderMessage.getMaxRetryAttempts());
        return false; // Stop processing
    }

        AstmMessage content = readContent(orderMessage);
        if (sendPolicy.isExpired(content, orderMessage.getCreatedAt(), LocalDateTime.now())) {
            giveUp(orderMessage, sendPolicy.expiredReason());
            return false;
        }
        long retryDelayMinutes = retryDelayMinutes(content);

        // Mark as PROCESSING to prevent other threads from picking it up.
        if (!repository.markAsProcessing(messageId)) {
            log.warn("Message {} is already being processed, skipping.", messageId);
            return false;
        }

        InstrumentConnectionHandler handler = astmServer.getConnectionHandler(orderMessage.getInstrumentName());

        // If the instrument is not connected, schedule a retry.
        if (handler == null || !handler.isConnected()) {
            log.warn("Instrument '{}' is not connected. Scheduling retry for order {}.", orderMessage.getInstrumentName(), messageId);
            scheduleRetry(orderMessage, retryDelayMinutes, "Instrument not connected");
            return false;
        }
        
        // If the instrument is busy (already sending/receiving), schedule a retry.
        if (handler.isBusy()) {
            log.warn("Instrument '{}' is busy. Scheduling retry for order {}.", orderMessage.getInstrumentName(), messageId);
            scheduleRetry(orderMessage, retryDelayMinutes, "Instrument is busy");
            return false;
        }

        try {
            //AstmMessage astmMessage = objectMapper.readValue(orderMessage.getMessageContent(), AstmMessage.class);
            
            // Queue the message. The handler's event loop will do the sending.
            handler.queueOrderForSending(orderMessage);
            
            // Since the message is now queued and managed by the handler, we mark it as successful here.
            //orderMessage.markSuccess();
            //repository.update(orderMessage);
            log.info("Successfully queued order {} for instrument '{}'.", messageId, orderMessage.getInstrumentName());
            return true;
           
        } catch (Exception e) {
            log.error("Failed to process order message {}: {}", messageId, e.getMessage(), e);
            scheduleRetry(orderMessage, retryDelayMinutes, "Processing exception");
            return false;
        }
    }

    /**
     * Scheduled method that runs periodically to process any PENDING orders
     * that were not sent immediately (e.g., due to the instrument being offline).
     */
    @Scheduled(fixedDelayString = "${lis.messaging.retry.schedule-interval-ms:60000}") // Check every minute
    public void processRetries() {
        
        log.debug("Running scheduled task to process pending orders...");
        
        List<OrderMessage> messagesToRetry = repository.findMessagesReadyForRetry(retryBatchSize);

        if (messagesToRetry.isEmpty()) {
            log.debug("No pending orders to retry.");
            return;
        }

        log.info("Found {} pending order(s) to process.", messagesToRetry.size());
        for (OrderMessage message : messagesToRetry) {
            processOrderMessage(message.getId());
        }
    }
    
    // --- InstrumentConnectionHandler.OrderOutcomeListener ---

    /** Called by the connection handler once every frame of the order was acknowledged by the instrument. */
    @Override
    public void onSent(OrderMessage order) {
        markAsSuccess(order.getId());
        if (order.getRawMessage() != null) {
            try {
                repository.saveSentMessage(order.getId(), order.getRawMessage(), order.getSentAt());
            } catch (Exception e) {
                // The analyzer has the order; a failed audit write must not turn it into a resend.
                log.warn("Order {}: could not store the sent ASTM text: {}", order.getMessageId(), e.getMessage());
            }
        }
        log.info("Order {} for instrument '{}' marked SUCCESS.", order.getMessageId(), order.getInstrumentName());
        orderStatusPublisher.publish(order, "SUCCESS", null);
    }

    /**
     * Called by the connection handler when an order could not be delivered (NAK, timeout, I/O error,
     * connection closed). The order goes back to PENDING with a retry delay, or to FAILED when the
     * retry budget is exhausted.
     */
    @Override
    public void onFailed(OrderMessage order, String reason) {
        OrderMessage current = repository.findById(order.getId()).orElse(order);
        if (current.getStatus() == OrderMessage.Status.SUCCESS) {
            return; // already acknowledged by another path; nothing to do
        }
        if (current.getRetryCount() + 1 >= current.getMaxRetryAttempts()) {
            current.markFailed("Max retries reached. Last error: " + reason);
            repository.update(current);
            orderStatusPublisher.publish(current, "FAILED", current.getErrorMessage());
            log.error("Order {} for instrument '{}' marked FAILED after {} attempts: {}",
                    current.getMessageId(), current.getInstrumentName(), current.getMaxRetryAttempts(), reason);
            return;
        }
        AstmMessage content = readContent(current);
        if (sendPolicy.isExpired(content, current.getCreatedAt(), LocalDateTime.now())) {
            giveUp(current, sendPolicy.expiredReason() + ". Last error: " + reason);
            return;
        }
        scheduleRetry(current, retryDelayMinutes(content), reason);
    }

    /** Converts the order times to the analyzer's clock and refuses a query answer that is too old. */
    @Override
    public String beforeSend(OrderMessage order, AstmMessage message) {
        if (sendPolicy.isExpired(message, order.getCreatedAt(), LocalDateTime.now())) {
            return sendPolicy.expiredReason();
        }
        sendPolicy.toAnalyzerTime(message);
        return null;
    }

    /** The handler did not send the order because beforeSend refused it: final, no retry. */
    @Override
    public void onDropped(OrderMessage order, String reason) {
        OrderMessage current = repository.findById(order.getId()).orElse(order);
        if (current.getStatus() == OrderMessage.Status.SUCCESS) {
            return;
        }
        giveUp(current, reason);
    }

    private void giveUp(OrderMessage order, String reason) {
        order.markFailed(reason);
        repository.update(order);
        orderStatusPublisher.publish(order, "FAILED", reason);
        log.warn("Order {} for instrument '{}' marked FAILED: {}", order.getMessageId(), order.getInstrumentName(), reason);
    }

    /**
     * A query answer is tried again on the next pass of the retry job (it is only valid for a short
     * time); any other order waits the normal delay.
     */
    private long retryDelayMinutes(AstmMessage content) {
        return OrderSendPolicy.isQueryAnswer(content) ? 0 : connectionRetryDelayMinutes;
    }

    private AstmMessage readContent(OrderMessage order) {
        try {
            return objectMapper.readValue(order.getMessageContent(), AstmMessage.class);
        } catch (Exception e) {
            return null; // not readable: treated as an ordinary order; the handler reports the real error
        }
    }

    /**
     * Updates the database record to schedule a retry for a message that couldn't be sent.
     */
    public void scheduleRetry(OrderMessage orderMessage, long delayMinutes, String reason) {
            orderMessage.incrementRetry(delayMinutes);
            orderMessage.setErrorMessage(reason);
            log.warn("Scheduling retry {}/{} for order {} in {} minutes. Reason: {}", 
                     orderMessage.getRetryCount(), orderMessage.getMaxRetryAttempts(), orderMessage.getMessageId(), delayMinutes, reason);
        repository.update(orderMessage);
    }
}