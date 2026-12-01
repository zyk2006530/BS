package cn.edu.approval.notification;

import cn.edu.approval.identity.AuthFailure;
import java.math.BigInteger;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Joins the caller's business transaction, with globally sorted inbox locks and no network IO. */
@Service
@Profile("db & !migrate")
public class NotificationDelivery {
  private static final BigInteger MAX = new BigInteger("18446744073709551615");
  private final JdbcTemplate jdbc;
  private final Clock clock;

  public NotificationDelivery(JdbcTemplate jdbc, Clock clock) {
    this.jdbc = jdbc;
    this.clock = clock;
  }

  public void deliver(String application, String version, Map<String, String> events) {
    enqueue(application, application + ":" + version, events);
  }

  public void enqueue(String application, String eventPrefix, Map<String, String> events) {
    if (!TransactionSynchronizationManager.isActualTransactionActive())
      throw new IllegalStateException("Notification delivery requires a business transaction");
    var users = events.keySet().stream().sorted(Comparator.comparing(BigInteger::new)).toList();
    // Acquire every inbox first. No second transaction/user lock is taken while holding
    // application.
    var boxes = new java.util.HashMap<String, Map<String, Object>>();
    for (String user : users) {
      var rows = jdbc.queryForList("SELECT * FROM inbox_state WHERE user_id=? FOR UPDATE", user);
      if (rows.size() != 1) throw new AuthFailure(503, "INBOX_REPAIR_REQUIRED", 0);
      boxes.put(user, rows.get(0));
    }
    for (String user : users) {
      String event = events.get(user), key = eventPrefix + ":" + event;
      if (!jdbc.queryForList(
              "SELECT id FROM notification WHERE recipient_id=? AND event_key=?", user, key)
          .isEmpty()) continue;
      var box = boxes.get(user);
      if (MAX.equals(new BigInteger(box.get("last_delivery_seq").toString()))
          || MAX.equals(new BigInteger(box.get("revision").toString())))
        throw new AuthFailure(409, "COUNTER_EXHAUSTED", 0);
      LocalDateTime now = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
      String sequence =
          new BigInteger(box.get("last_delivery_seq").toString()).add(BigInteger.ONE).toString();
      jdbc.update(
          "UPDATE inbox_state SET last_delivery_seq=?,revision=revision+1,updated_at=? WHERE user_id=?",
          sequence,
          now,
          user);
      jdbc.update(
          "INSERT INTO notification(recipient_id,application_id,delivery_seq,event_key,type,summary,created_at) VALUES (?,?,?,?,?,'申请状态更新',?)",
          user,
          application,
          sequence,
          key,
          event,
          now);
      jdbc.update(
          "INSERT INTO mail_delivery(notification_id,recipient_email_snapshot,status,attempts,next_retry_at,created_at,updated_at) SELECT n.id,u.email,'PENDING',0,?,?,? FROM notification n JOIN `user` u ON u.id=n.recipient_id WHERE n.recipient_id=? AND n.delivery_seq=?",
          now,
          now,
          now,
          user,
          sequence);
    }
  }
}
