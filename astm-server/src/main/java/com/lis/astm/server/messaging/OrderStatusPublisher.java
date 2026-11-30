package com.lis.astm.server.messaging;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lis.astm.server.config.AppConfig;
import com.lis.astm.server.model.OrderMessage;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Tells the Core LIS what became of an order it sent: {@code SUCCESS} when the analyzer
 * acknowledged it, {@code FAILED} when the retries are used up.
 *
 * <p>Published as {@code messageType = ORDER_STATUS} to the instrument's exchange with
 * {@code orderStatusRoutingKey} (results lane). Body:
 * {@code {messageType, instrumentName, specimenId, orderMessageId, status, error}} where
 * {@code orderMessageId} is the AMQP message-id the Core LIS gave the order.
 *
 * <p>Best effort: the outcome is already in {@code AnalyzerOutboundOrders}, so a failed publish is
 * logged and not retried, and it never changes the outcome of the order itself.
 */
@Component
@Slf4j
@RequiredArgsConstructor
public class OrderStatusPublisher {

    public static final String MESSAGE_TYPE = "ORDER_STATUS";

    private final RabbitTemplate rabbitTemplate;
    private final AppConfig appConfig;
    private final ObjectMapper objectMapper;

    public void publish(OrderMessage order, String status, String error) {
        try {
            AppConfig.InstrumentConfig instrument = findInstrumentConfig(order.getInstrumentName());
            if (instrument == null || isEmpty(instrument.getExchangeName())
                    || isEmpty(instrument.routingKeyFor(MESSAGE_TYPE))) {
                log.warn("Order {}: no exchange/routing key for instrument '{}'; status {} not reported.",
                        order.getMessageId(), order.getInstrumentName(), status);
                return;
            }
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("messageType", MESSAGE_TYPE);
            body.put("instrumentName", order.getInstrumentName());
            body.put("specimenId", specimenIdOf(order));
            body.put("orderMessageId", order.getMessageId());
            body.put("status", status);
            body.put("error", error);
            String json = objectMapper.writeValueAsString(body);

            rabbitTemplate.convertAndSend(instrument.getExchangeName(), instrument.routingKeyFor(MESSAGE_TYPE), json,
                    message -> {
                        message.getMessageProperties().setMessageId(order.getMessageId() + ":" + status);
                        message.getMessageProperties().setContentType(MessageProperties.CONTENT_TYPE_JSON);
                        message.getMessageProperties().setContentEncoding("UTF-8");
                        message.getMessageProperties().setHeader("source", ResultQueuePublisher.SOURCE);
                        message.getMessageProperties().setHeader("contractVersion", ResultQueuePublisher.CONTRACT_VERSION);
                        message.getMessageProperties().setHeader("instrumentName", order.getInstrumentName());
                        message.getMessageProperties().setHeader("messageType", MESSAGE_TYPE);
                        return message;
                    });
            log.info("Order {} for instrument '{}': reported {} to the LIS.", order.getMessageId(),
                    order.getInstrumentName(), status);
        } catch (Exception e) {
            log.warn("Order {}: could not report status {} to the LIS: {}", order.getMessageId(), status, e.getMessage());
        }
    }

    /** The sample the order was for, read from the order JSON ({@code orderRecords[0].specimenId}). */
    private String specimenIdOf(OrderMessage order) {
        try {
            JsonNode specimen = objectMapper.readTree(order.getMessageContent()).path("orderRecords").path(0).path("specimenId");
            return specimen.isMissingNode() || specimen.isNull() ? null : specimen.asText();
        } catch (Exception e) {
            return null;
        }
    }

    private AppConfig.InstrumentConfig findInstrumentConfig(String instrumentName) {
        if (instrumentName == null || appConfig.getInstruments() == null) {
            return null;
        }
        for (AppConfig.InstrumentConfig config : appConfig.getInstruments()) {
            if (instrumentName.equals(config.getName())) {
                return config;
            }
        }
        return null;
    }

    private static boolean isEmpty(String s) {
        return s == null || s.trim().isEmpty();
    }
}
