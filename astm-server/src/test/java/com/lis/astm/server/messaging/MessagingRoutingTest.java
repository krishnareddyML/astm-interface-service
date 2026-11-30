package com.lis.astm.server.messaging;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.lis.astm.model.AstmMessage;
import com.lis.astm.server.config.AppConfig;
import com.lis.astm.server.core.ASTMServer;
import com.lis.astm.server.model.OrderMessage;
import com.lis.astm.server.service.OrderMessageService;
import com.lis.astm.server.service.ServerMessageService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessagePostProcessor;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.core.ReturnedMessage;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

import java.util.Collections;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Standard Infinity LIS topology: routing keys per message type, broker confirms, order rejection. */
class MessagingRoutingTest {

    private AppConfig appConfig;
    private AppConfig.InstrumentConfig sysmex;
    private RabbitTemplate rabbitTemplate;
    private ServerMessageService serverMessageService;
    private ResultQueuePublisher publisher;

    @BeforeEach
    void setUp() {
        sysmex = new AppConfig.InstrumentConfig();
        sysmex.setName("SysmexXN");
        sysmex.setEnabled(true);
        sysmex.setExchangeName("lis.inbound.x");
        sysmex.setResultsRoutingKey("results.instrument.astm");
        sysmex.setQcRoutingKey("results.instrument.astm.qc");
        sysmex.setQueryRoutingKey("queries.instrument.astm");
        sysmex.setOrderStatusRoutingKey("results.instrument.astm.status");
        sysmex.setOrderQueueName("lis.orders.instrument.astm.outbound.q");

        appConfig = new AppConfig();
        appConfig.setInstruments(Collections.singletonList(sysmex));
        AppConfig.MessagingConfig messaging = new AppConfig.MessagingConfig();
        messaging.setEnabled(true);
        appConfig.setMessaging(messaging);

        rabbitTemplate = mock(RabbitTemplate.class);
        serverMessageService = mock(ServerMessageService.class);
        ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
        publisher = new ResultQueuePublisher(rabbitTemplate, appConfig, mapper, serverMessageService);
    }

    @Test
    void routingKeyDependsOnMessageType() {
        assertEquals("results.instrument.astm", sysmex.routingKeyFor("RESULT"));
        assertEquals("results.instrument.astm", sysmex.routingKeyFor("RETRY_RESULT"));
        assertEquals("results.instrument.astm.qc", sysmex.routingKeyFor("QC_RESULT"));
        assertEquals("results.instrument.astm.qc", sysmex.routingKeyFor("RETRY_QC_RESULT"));
        assertEquals("queries.instrument.astm", sysmex.routingKeyFor("QUERY"));
        assertEquals("results.instrument.astm", sysmex.routingKeyFor(null));

        sysmex.setQcRoutingKey(null);
        sysmex.setQueryRoutingKey("");
        assertEquals("results.instrument.astm", sysmex.routingKeyFor("QC_RESULT"), "legacy config: one key for all");
        assertEquals("results.instrument.astm", sysmex.routingKeyFor("QUERY"));
    }

    @Test
    void qcResultIsPublishedWithItsOwnKeyAndMarkedPublishedAfterAck() {
        brokerAnswers(true, null);

        publisher.publishResult(7L, message("QC_RESULT"));

        verify(rabbitTemplate).convertAndSend(eq("lis.inbound.x"), eq("results.instrument.astm.qc"), anyString(),
                any(MessagePostProcessor.class), any(CorrelationData.class));
        verify(serverMessageService).markAsPublished(7L);
    }

    @Test
    void publishedMessageCarriesIdAndSource() {
        brokerAnswers(true, null);
        org.mockito.ArgumentCaptor<MessagePostProcessor> processor = org.mockito.ArgumentCaptor.forClass(MessagePostProcessor.class);

        publisher.publishResult(7L, "m-1", message("QUERY"));

        verify(rabbitTemplate).convertAndSend(eq("lis.inbound.x"), eq("queries.instrument.astm"), anyString(),
                processor.capture(), any(CorrelationData.class));
        MessageProperties sent = processor.getValue()
                .postProcessMessage(new Message(new byte[0], new MessageProperties())).getMessageProperties();
        assertEquals("m-1", sent.getMessageId(), "a retry of the same row must carry the same id");
        assertEquals("application/json", sent.getContentType());
        assertEquals("ASTM", sent.getHeader("source"));
        assertEquals(Integer.valueOf(1), sent.getHeader("contractVersion"));
        assertEquals("SysmexXN", sent.getHeader("instrumentName"));
        assertEquals("QUERY", sent.getHeader("messageType"));
    }

    @Test
    void nackedPublishIsRetriedNotMarkedPublished() {
        brokerAnswers(false, null);

        assertThrows(AmqpException.class, () -> publisher.publishResult(8L, message("RESULT")));

        verify(serverMessageService, never()).markAsPublished(anyLong());
        verify(serverMessageService).markForRetryPublishing(eq(8L), anyString());
    }

    @Test
    void unroutablePublishIsRetriedNotMarkedPublished() {
        ReturnedMessage returned = new ReturnedMessage(new Message(new byte[0], new MessageProperties()),
                312, "NO_ROUTE", "lis.inbound.x", "results.instrument.astm");
        brokerAnswers(true, returned);

        AmqpException e = assertThrows(AmqpException.class, () -> publisher.publishResult(9L, message("RESULT")));

        assertTrue(e.getMessage().contains("unroutable"), e.getMessage());
        verify(serverMessageService, never()).markAsPublished(anyLong());
        verify(serverMessageService).markForRetryPublishing(eq(9L), anyString());
    }

    @Test
    void orderListenerDeadLettersInvalidOrUnknownOrdersAndStoresValidOnes() {
        OrderMessageService orderService = mock(OrderMessageService.class);
        ASTMServer server = mock(ASTMServer.class);
        OrderQueueListener listener = new OrderQueueListener(orderService, server, new ObjectMapper(), appConfig);

        assertThrows(AmqpRejectAndDontRequeueException.class, () -> listener.handleOrderMessage("not json"));
        assertThrows(AmqpRejectAndDontRequeueException.class, () -> listener.handleOrderMessage("{}"));
        assertThrows(AmqpRejectAndDontRequeueException.class,
                () -> listener.handleOrderMessage("{\"instrumentName\":\"Cobas\"}"));
        verify(orderService, never()).saveOrderMessage(anyString(), anyString(), any());

        String valid = "{\"instrumentName\":\"SysmexXN\"}";
        when(orderService.saveOrderMessage(valid, "SysmexXN", null)).thenReturn(OrderMessage.builder().id(1L).build());
        listener.handleOrderMessage(valid); // instrument not connected: stored for the retry job
        verify(orderService).saveOrderMessage(valid, "SysmexXN", null);
    }

    @Test
    void orderIsStoredUnderTheLisMessageIdAndADuplicateDeliveryIsIgnored() {
        OrderMessageService orderService = mock(OrderMessageService.class);
        OrderQueueListener listener = new OrderQueueListener(orderService, mock(ASTMServer.class), new ObjectMapper(), appConfig);
        String valid = "{\"instrumentName\":\"SysmexXN\"}";
        when(orderService.saveOrderMessage(valid, "SysmexXN", "q-1-o1")).thenReturn(OrderMessage.builder().id(1L).build());

        listener.handleOrderMessage(valid, "q-1-o1");
        verify(orderService).saveOrderMessage(valid, "SysmexXN", "q-1-o1");

        when(orderService.isAlreadyStored("q-1-o1")).thenReturn(true);
        listener.handleOrderMessage(valid, "q-1-o1");
        verify(orderService, times(1)).saveOrderMessage(anyString(), anyString(), any());
    }

    @Test
    void orderOutcomeIsReportedToTheLisOnTheStatusKey() throws Exception {
        assertEquals("results.instrument.astm.status", sysmex.routingKeyFor("ORDER_STATUS"));
        ObjectMapper mapper = new ObjectMapper();
        OrderStatusPublisher statusPublisher = new OrderStatusPublisher(rabbitTemplate, appConfig, mapper);
        OrderMessage order = OrderMessage.builder().id(5L).messageId("q-1-o1").instrumentName("SysmexXN")
                .messageContent("{\"instrumentName\":\"SysmexXN\",\"orderRecords\":[{\"specimenId\":\"2000000144\"}]}")
                .build();

        statusPublisher.publish(order, "FAILED", "Max retries reached. Last error: NAK");

        org.mockito.ArgumentCaptor<String> body = org.mockito.ArgumentCaptor.forClass(String.class);
        org.mockito.ArgumentCaptor<MessagePostProcessor> post = org.mockito.ArgumentCaptor.forClass(MessagePostProcessor.class);
        verify(rabbitTemplate).convertAndSend(eq("lis.inbound.x"), eq("results.instrument.astm.status"), body.capture(),
                post.capture());
        com.fasterxml.jackson.databind.JsonNode json = mapper.readTree(body.getValue());
        assertEquals("ORDER_STATUS", json.path("messageType").asText());
        assertEquals("SysmexXN", json.path("instrumentName").asText());
        assertEquals("2000000144", json.path("specimenId").asText());
        assertEquals("q-1-o1", json.path("orderMessageId").asText());
        assertEquals("FAILED", json.path("status").asText());
        assertTrue(json.path("error").asText().contains("NAK"));
        Message sent = post.getValue().postProcessMessage(new Message(new byte[0], new MessageProperties()));
        assertEquals("q-1-o1:FAILED", sent.getMessageProperties().getMessageId());
        assertEquals("ASTM", sent.getMessageProperties().getHeader("source"));
        assertEquals("ORDER_STATUS", sent.getMessageProperties().getHeader("messageType"));

        // reporting is best effort: a broker failure must not change the outcome of the order
        doThrow(new AmqpException("broker down")).when(rabbitTemplate)
                .convertAndSend(anyString(), anyString(), any(Object.class), any(MessagePostProcessor.class));
        statusPublisher.publish(order, "SUCCESS", null);
    }

    private void brokerAnswers(boolean ack, ReturnedMessage returned) {
        doAnswer(invocation -> {
            CorrelationData correlation = invocation.getArgument(4);
            if (returned != null) correlation.setReturned(returned);
            correlation.getFuture().set(new CorrelationData.Confirm(ack, ack ? null : "reject-publish"));
            return null;
        }).when(rabbitTemplate).convertAndSend(anyString(), anyString(), any(Object.class),
                any(MessagePostProcessor.class), any(CorrelationData.class));
    }

    private static AstmMessage message(String type) {
        AstmMessage m = new AstmMessage();
        m.setInstrumentName("SysmexXN");
        m.setMessageType(type);
        return m;
    }
}
