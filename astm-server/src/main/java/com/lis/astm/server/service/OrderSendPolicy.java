package com.lis.astm.server.service;

import com.lis.astm.model.AstmMessage;
import com.lis.astm.model.OrderRecord;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;

/**
 * Two rules that apply to every order just before it goes to an analyzer, whatever the driver.
 *
 * <p><b>A query answer expires.</b> An order whose report type is {@code Q} (tests to run) or
 * {@code Y} (nothing to run) answers a query of the analyzer. The analyzer waits for it only for
 * a short time, and the answer describes the tube at the moment of the query. Delivered minutes
 * later it can be wrong (the tube was resulted in between) and it holds the line while the
 * analyzer wants to send. Such an order is therefore sent only within its validity; after that it
 * is given up. Other orders (a worklist pushed by the LIS) keep the normal retry rule.
 *
 * <p><b>Order times are converted to the analyzer's clock.</b> The Core LIS stores and sends
 * date-times in UTC without an offset. The analyzer shows what it gets, so the times are converted
 * from the configured source zone to the zone of this server, which stands next to the analyzer.
 */
public class OrderSendPolicy {

    private final long queryAnswerValiditySeconds;
    private final ZoneId orderTimeZone;
    private final ZoneId localZone;

    /**
     * @param queryAnswerValiditySeconds how long a query answer may still be sent after it arrived;
     *                                   0 or less: never expires
     * @param orderTimeZone              zone of the date-times in the order JSON (for example
     *                                   {@code UTC}); null or blank: the times are sent as they are
     * @param localZone                  zone of the analyzer's clock
     */
    public OrderSendPolicy(long queryAnswerValiditySeconds, String orderTimeZone, ZoneId localZone) {
        this.queryAnswerValiditySeconds = queryAnswerValiditySeconds;
        this.orderTimeZone = orderTimeZone == null || orderTimeZone.trim().isEmpty()
                ? null : ZoneId.of(orderTimeZone.trim());
        this.localZone = localZone;
    }

    /** True when every order record carries report type Q or Y: the message answers an analyzer query. */
    public static boolean isQueryAnswer(AstmMessage message) {
        if (message == null) return false;
        List<OrderRecord> orders = message.getOrderRecords();
        if (orders == null || orders.isEmpty()) return false;
        for (OrderRecord o : orders) {
            String type = o == null || o.getReportTypes() == null ? "" : o.getReportTypes().trim();
            if (!"Q".equalsIgnoreCase(type) && !"Y".equalsIgnoreCase(type)) return false;
        }
        return true;
    }

    /** True when the message is a query answer that arrived longer ago than its validity. */
    public boolean isExpired(AstmMessage message, LocalDateTime receivedAt, LocalDateTime now) {
        if (queryAnswerValiditySeconds <= 0 || receivedAt == null || !isQueryAnswer(message)) return false;
        return Duration.between(receivedAt, now).getSeconds() > queryAnswerValiditySeconds;
    }

    public String expiredReason() {
        return "Query answer expired: not delivered within " + queryAnswerValiditySeconds + " s";
    }

    /** Converts the order times of the message from the order zone to the analyzer's zone, in place. */
    public void toAnalyzerTime(AstmMessage message) {
        if (orderTimeZone == null || message == null || message.getOrderRecords() == null) return;
        for (OrderRecord o : message.getOrderRecords()) {
            if (o == null) continue;
            o.setRequestedDateTime(convert(o.getRequestedDateTime()));
            o.setSpecimenCollectionDateTime(convert(o.getSpecimenCollectionDateTime()));
        }
    }

    private LocalDateTime convert(LocalDateTime t) {
        return t == null ? null : t.atZone(orderTimeZone).withZoneSameInstant(localZone).toLocalDateTime();
    }
}
