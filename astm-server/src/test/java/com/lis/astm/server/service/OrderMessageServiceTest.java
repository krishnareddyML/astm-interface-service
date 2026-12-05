package com.lis.astm.server.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.lis.astm.model.AstmMessage;
import com.lis.astm.server.core.ASTMServer;
import com.lis.astm.server.core.InstrumentConnectionHandler;
import com.lis.astm.server.messaging.OrderStatusPublisher;
import com.lis.astm.server.model.OrderMessage;
import com.lis.astm.server.repository.OrderMessageRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * An order that answers an analyzer query (report type Q or Y) is only good for a short time: it is
 * retried quickly and given up when it is too old. Any other order keeps the long retry delay.
 * Order times of the Core LIS (UTC) are converted to the analyzer's clock.
 */
class OrderMessageServiceTest {

    private static final String ANSWER_WITH_TESTS = "{\"instrumentName\":\"SysmexXN\",\"orderRecords\":[{\"specimenId\":\"2000000144\","
            + "\"universalTestId\":\"HGB\\\\HCT\",\"reportTypes\":\"Q\",\"requestedDateTime\":\"20261202052221\"}]}";
    private static final String EMPTY_ANSWER = "{\"instrumentName\":\"SysmexXN\",\"orderRecords\":[{\"specimenId\":\"2000000144\","
            + "\"reportTypes\":\"Y\"}]}";
    private static final String WORKLIST_ORDER = "{\"instrumentName\":\"OrthoVision\",\"orderRecords\":[{\"specimenId\":\"SPEC1\","
            + "\"universalTestId\":\"ABO\"}]}";

    private final ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
    private OrderMessageRepository repository;
    private ASTMServer astmServer;
    private OrderStatusPublisher statusPublisher;
    private OrderMessageService service;

    @BeforeEach
    void setUp() {
        repository = mock(OrderMessageRepository.class);
        astmServer = mock(ASTMServer.class);
        statusPublisher = mock(OrderStatusPublisher.class);
        service = new OrderMessageService(repository, astmServer, objectMapper, statusPublisher);
        ReflectionTestUtils.setField(service, "connectionRetryDelayMinutes", 5L);
        service.setSendPolicy(new OrderSendPolicy(120, "UTC", ZoneId.of("Asia/Kolkata")));
    }

    private OrderMessage stored(String json, int ageSeconds) {
        OrderMessage order = OrderMessage.builder()
                .id(4L).messageId("q-1-o1").instrumentName("SysmexXN").messageContent(json)
                .status(OrderMessage.Status.PROCESSING).retryCount(0).maxRetryAttempts(3)
                .createdAt(LocalDateTime.now().minusSeconds(ageSeconds))
                .build();
        when(repository.findById(4L)).thenReturn(Optional.of(order));
        return order;
    }

    @Test
    void freshQueryAnswerIsRetriedOnTheNextPassNotAfterMinutes() {
        OrderMessage order = stored(ANSWER_WITH_TESTS, 20);

        service.onFailed(order, "Instrument did not acknowledge the order");

        assertEquals(OrderMessage.Status.PENDING, order.getStatus());
        assertEquals(1, order.getRetryCount());
        assertFalse(order.getNextRetryAt().isAfter(LocalDateTime.now()), "due at once");
        verify(statusPublisher, never()).publish(any(), anyString(), any());
    }

    @Test
    void oldQueryAnswerIsGivenUpAndReportedToTheLis() {
        OrderMessage order = stored(EMPTY_ANSWER, 200);

        service.onFailed(order, "Instrument did not acknowledge the order");

        assertEquals(OrderMessage.Status.FAILED, order.getStatus());
        assertTrue(order.getErrorMessage().startsWith("Query answer expired: not delivered within 120 s"), order.getErrorMessage());
        verify(repository).update(order);
        verify(statusPublisher).publish(eq(order), eq("FAILED"), contains("Query answer expired"));
    }

    @Test
    void oldQueryAnswerIsNotQueuedAgainByTheRetryJob() {
        OrderMessage order = stored(ANSWER_WITH_TESTS, 200);
        order.setStatus(OrderMessage.Status.PENDING);

        assertFalse(service.processOrderMessage(4L));

        assertEquals(OrderMessage.Status.FAILED, order.getStatus());
        verify(repository, never()).markAsProcessing(anyLong());
        verify(astmServer, never()).getConnectionHandler(anyString());
        verify(statusPublisher).publish(eq(order), eq("FAILED"), contains("Query answer expired"));
    }

    @Test
    void anOrdinaryOrderKeepsTheLongRetryDelayHoweverOldItIs() {
        OrderMessage order = stored(WORKLIST_ORDER, 3600);

        service.onFailed(order, "Instrument did not acknowledge the order");

        assertEquals(OrderMessage.Status.PENDING, order.getStatus());
        assertTrue(order.getNextRetryAt().isAfter(LocalDateTime.now().plusMinutes(4)), "normal delay of 5 minutes");
        verify(statusPublisher, never()).publish(any(), anyString(), any());
    }

    @Test
    void beforeSendRefusesAnOldQueryAnswerThatWaitedInTheHandler() throws Exception {
        OrderMessage order = stored(ANSWER_WITH_TESTS, 200);
        AstmMessage message = objectMapper.readValue(ANSWER_WITH_TESTS, AstmMessage.class);

        String reason = service.beforeSend(order, message);
        assertEquals("Query answer expired: not delivered within 120 s", reason);

        service.onDropped(order, reason);
        assertEquals(OrderMessage.Status.FAILED, order.getStatus());
        verify(statusPublisher).publish(order, "FAILED", reason);
    }

    @Test
    void beforeSendConvertsTheUtcOrderTimeToTheAnalyzerClock() throws Exception {
        OrderMessage order = stored(ANSWER_WITH_TESTS, 5);
        AstmMessage message = objectMapper.readValue(ANSWER_WITH_TESTS, AstmMessage.class);

        assertNull(service.beforeSend(order, message));

        // 05:22:21 UTC is 10:52:21 in the lab (UTC+5:30)
        assertEquals(LocalDateTime.of(2026, 12, 2, 10, 52, 21), message.getOrderRecords().get(0).getRequestedDateTime());
    }

    @Test
    void orderTimesAreLeftAloneWhenNoZoneIsConfigured() throws Exception {
        service.setSendPolicy(new OrderSendPolicy(120, "", ZoneId.of("Asia/Kolkata")));
        AstmMessage message = objectMapper.readValue(ANSWER_WITH_TESTS, AstmMessage.class);

        assertNull(service.beforeSend(stored(ANSWER_WITH_TESTS, 5), message));

        assertEquals(LocalDateTime.of(2026, 12, 2, 5, 22, 21), message.getOrderRecords().get(0).getRequestedDateTime());
    }

    @Test
    void aQueryAnswerNeverExpiresWhenTheValidityIsZero() {
        service.setSendPolicy(new OrderSendPolicy(0, "UTC", ZoneId.of("Asia/Kolkata")));
        OrderMessage order = stored(EMPTY_ANSWER, 3600);

        service.onFailed(order, "Instrument did not acknowledge the order");

        assertEquals(OrderMessage.Status.PENDING, order.getStatus());
    }

    @Test
    void theHandlerInterfaceSendsByDefault() {
        InstrumentConnectionHandler.OrderOutcomeListener plain = new InstrumentConnectionHandler.OrderOutcomeListener() {
            @Override public void onSent(OrderMessage order) { }
            @Override public void onFailed(OrderMessage order, String reason) { }
        };
        assertNull(plain.beforeSend(new OrderMessage(), new AstmMessage()));
    }
}
