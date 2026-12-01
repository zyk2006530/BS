package cn.edu.approval.notification;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import cn.edu.approval.identity.AuthFailure;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class NotificationDeliveryTest {
  private final Clock clock = Clock.fixed(Instant.parse("2026-12-01T00:00:00Z"), ZoneOffset.UTC);

  @AfterEach
  void clearTransaction() {
    TransactionSynchronizationManager.setActualTransactionActive(false);
  }

  @Test
  void refusesAutocommit() {
    var delivery = new NotificationDelivery(mock(JdbcTemplate.class), clock);
    assertThrows(
        IllegalStateException.class, () -> delivery.deliver("1", "1", Map.of("2", "PENDING")));
  }

  @Test
  void locksAllInboxesInNumericOrderAndDeduplicatesBeforeCounterExhaustion() {
    List<String> calls = new ArrayList<>();
    JdbcTemplate jdbc =
        mock(
            JdbcTemplate.class,
            invocation -> {
              String method = invocation.getMethod().getName();
              if (method.equals("queryForList")) {
                String sql = invocation.getArgument(0);
                String user = invocation.getArgument(1).toString();
                if (sql.contains("inbox_state")) {
                  calls.add("lock:" + user);
                  return List.of(
                      Map.of(
                          "last_delivery_seq",
                          "18446744073709551615",
                          "revision",
                          "18446744073709551615"));
                }
                calls.add("dedup:" + user);
                return List.of(Map.of("id", "8"));
              }
              if (method.equals("update"))
                throw new AssertionError("Duplicate must not update any row");
              return null;
            });
    TransactionSynchronizationManager.setActualTransactionActive(true);
    new NotificationDelivery(jdbc, clock)
        .deliver("1", "4", Map.of("10", "PENDING", "2", "WITHDRAWN"));
    assertEquals(List.of("lock:2", "lock:10", "dedup:2", "dedup:10"), calls);
  }

  @Test
  void missingInboxAbortsRatherThanRepairingUnderApplicationLock() {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    when(jdbc.queryForList(any(String.class), any(Object.class))).thenReturn(List.of());
    TransactionSynchronizationManager.setActualTransactionActive(true);
    AuthFailure failure =
        assertThrows(
            AuthFailure.class,
            () -> new NotificationDelivery(jdbc, clock).deliver("1", "1", Map.of("2", "PENDING")));
    assertEquals("INBOX_REPAIR_REQUIRED", failure.code());
  }
}
