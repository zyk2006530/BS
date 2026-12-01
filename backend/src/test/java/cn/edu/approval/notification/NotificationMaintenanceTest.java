package cn.edu.approval.notification;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

class NotificationMaintenanceTest {
  @Test
  void smtpIsOutsideTransactionsAndInflightIncludesFencedWriteback() {
    AtomicBoolean transaction = new AtomicBoolean();
    List<String> updates = new ArrayList<>();
    PlatformTransactionManager manager =
        mock(
            PlatformTransactionManager.class,
            invocation -> {
              switch (invocation.getMethod().getName()) {
                case "getTransaction":
                  transaction.set(true);
                  return new SimpleTransactionStatus();
                case "commit", "rollback":
                  transaction.set(false);
                  return null;
                default:
                  return null;
              }
            });
    JdbcTemplate jdbc =
        mock(
            JdbcTemplate.class,
            invocation -> {
              String method = invocation.getMethod().getName();
              if (method.equals("queryForList"))
                return List.of(
                    Map.of(
                        "id",
                        "1",
                        "attempts",
                        0,
                        "notification_id",
                        "2",
                        "recipient_email_snapshot",
                        "test@example.com"));
              if (method.equals("queryForMap"))
                return Map.of("application_no", "APP-1", "type", "APPROVED");
              if (method.equals("update")) {
                assertTrue(transaction.get());
                updates.add(invocation.getArgument(0));
                return 1;
              }
              if (method.equals("queryForObject")) return 0L;
              return null;
            });
    var sender = mock(NotificationMailSender.class);
    var worker =
        new NotificationMaintenance(
            jdbc,
            mock(NotificationDelivery.class),
            sender,
            Clock.fixed(Instant.parse("2026-12-01T00:00:00Z"), ZoneOffset.UTC),
            manager);
    doAnswer(
            invocation -> {
              assertFalse(transaction.get());
              assertEquals(1, worker.inFlight());
              worker.setPaused(true);
              assertFalse(worker.isQuiescent());
              return null;
            })
        .when(sender)
        .send("test@example.com", "APP-1", "APPROVED");
    worker.dispatchMail();
    assertEquals(0, worker.inFlight());
    assertTrue(worker.isQuiescent());
    assertEquals(2, updates.size());
    assertTrue(updates.get(0).contains("lease_token=?"));
    assertTrue(updates.get(1).contains("AND status='PROCESSING' AND lease_token=?"));
  }

  @Test
  void expiredDatabaseLeaseDoesNotMeanMaintenanceDrainedAndPauseRejectsAdmission() {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    when(jdbc.queryForObject(anyString(), eq(Long.class))).thenReturn(1L);
    var worker =
        new NotificationMaintenance(
            jdbc,
            mock(NotificationDelivery.class),
            mock(NotificationMailSender.class),
            Clock.systemUTC(),
            mock(PlatformTransactionManager.class));
    worker.setPaused(true);
    worker.dispatchMail();
    worker.scanReminders();
    worker.repairInboxes();
    assertEquals(0, worker.inFlight());
    assertFalse(worker.isQuiescent());
  }

  @Test
  void failedSendPersistsOneMinuteRetryWithoutLeakingErrorText() {
    List<Object[]> updates = new ArrayList<>();
    JdbcTemplate jdbc =
        mock(
            JdbcTemplate.class,
            invocation -> {
              String method = invocation.getMethod().getName();
              if (method.equals("queryForList"))
                return List.of(
                    Map.of(
                        "id",
                        "1",
                        "attempts",
                        0,
                        "notification_id",
                        "2",
                        "recipient_email_snapshot",
                        "test@example.com"));
              if (method.equals("queryForMap"))
                return Map.of("application_no", "APP-1", "type", "APPROVED");
              if (method.equals("update")) {
                updates.add(invocation.getArguments());
                return 1;
              }
              return null;
            });
    var sender = mock(NotificationMailSender.class);
    var manager =
        mock(
            PlatformTransactionManager.class,
            invocation ->
                invocation.getMethod().getName().equals("getTransaction")
                    ? new SimpleTransactionStatus()
                    : null);
    var worker =
        new NotificationMaintenance(
            jdbc,
            mock(NotificationDelivery.class),
            sender,
            Clock.fixed(Instant.parse("2026-12-01T00:00:00Z"), ZoneOffset.UTC),
            manager);
    doAnswer(
            invocation -> {
              worker.setPaused(true);
              throw new IllegalStateException("password secret SMTP details");
            })
        .when(sender)
        .send("test@example.com", "APP-1", "APPROVED");
    worker.dispatchMail();
    assertEquals(2, updates.size());
    assertTrue(updates.get(1)[0].toString().contains("last_error='MAIL_SEND_FAILED'"));
    assertEquals(LocalDateTime.parse("2026-12-01T00:01:00"), updates.get(1)[1]);
  }
}
