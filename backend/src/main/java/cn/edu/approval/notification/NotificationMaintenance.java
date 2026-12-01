package cn.edu.approval.notification;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** Short durable claims and result transactions surround, never include, network calls. */
@Component
@Profile("db & !migrate")
public class NotificationMaintenance {
  private static final Logger LOG = LoggerFactory.getLogger(NotificationMaintenance.class);
  private final JdbcTemplate jdbc;
  private final NotificationDelivery delivery;
  private final NotificationMailSender sender;
  private final Clock clock;
  private final TransactionTemplate tx;
  private boolean paused;
  private int inFlight;

  public NotificationMaintenance(
      JdbcTemplate jdbc,
      NotificationDelivery delivery,
      NotificationMailSender sender,
      Clock clock,
      PlatformTransactionManager manager) {
    this.jdbc = jdbc;
    this.delivery = delivery;
    this.sender = sender;
    this.clock = clock;
    tx = new TransactionTemplate(manager);
    tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
  }

  /** Pause is atomic with admission. Already admitted work must finish and write back. */
  public synchronized void setPaused(boolean value) {
    paused = value;
  }

  public synchronized int inFlight() {
    return inFlight;
  }

  private synchronized boolean enter() {
    if (paused) return false;
    inFlight++;
    return true;
  }

  private synchronized void leave() {
    inFlight--;
  }

  /** A stale lease is NOT proof of quiescence. Unknown PROCESSING rows block maintenance. */
  public boolean isQuiescent() {
    synchronized (this) {
      if (!paused || inFlight != 0) return false;
    }
    return jdbc.queryForObject(
            "SELECT COUNT(*) FROM mail_delivery WHERE status='PROCESSING'", Long.class)
        == 0;
  }

  @Scheduled(fixedDelayString = "${app.notifications.mail-delay-ms:10000}")
  public void dispatchMail() {
    if (!enter()) return;
    try {
      for (int i = 0; i < 20; i++) {
        synchronized (this) {
          if (paused) break;
        }
        Claim claim = claimIfRunning();
        if (claim == null) break;
        boolean sent = false;
        try {
          sender.send(claim.email(), claim.applicationNo(), claim.event());
          sent = true;
        } catch (RuntimeException ex) {
          LOG.warn("Notification mail delivery failed for task {}", claim.id());
        }
        final boolean success = sent;
        tx.execute(
            s -> {
              if (success)
                jdbc.update(
                    "UPDATE mail_delivery SET status='SENT',lease_token=NULL,lease_until=NULL,next_retry_at=NULL,last_error=NULL,updated_at=? WHERE id=? AND status='PROCESSING' AND lease_token=?",
                    now(),
                    claim.id(),
                    claim.token());
              else
                jdbc.update(
                    "UPDATE mail_delivery SET status='PENDING',lease_token=NULL,lease_until=NULL,next_retry_at=?,last_error='MAIL_SEND_FAILED',updated_at=? WHERE id=? AND status='PROCESSING' AND lease_token=?",
                    now().plusMinutes(retryMinutes(claim.attempt())),
                    now(),
                    claim.id(),
                    claim.token());
              return null;
            });
      }
    } catch (RuntimeException ex) {
      LOG.warn("Notification mail queue unavailable");
    } finally {
      leave();
    }
  }

  private synchronized Claim claimIfRunning() {
    return paused ? null : tx.execute(s -> claim());
  }

  private Claim claim() {
    var rows =
        jdbc.queryForList(
            "SELECT * FROM mail_delivery WHERE (status='PENDING' AND (next_retry_at IS NULL OR next_retry_at<=?)) OR (status='PROCESSING' AND lease_until<=?) ORDER BY id LIMIT 1 FOR UPDATE SKIP LOCKED",
            now(),
            now());
    if (rows.isEmpty()) return null;
    var row = rows.get(0);
    String token = UUID.randomUUID().toString();
    long attempts = ((Number) row.get("attempts")).longValue();
    if (attempts >= 4294967295L) throw new IllegalStateException("Mail attempt counter exhausted");
    jdbc.update(
        "UPDATE mail_delivery SET status='PROCESSING',attempts=attempts+1,lease_token=?,lease_until=?,updated_at=? WHERE id=?",
        token,
        now().plusMinutes(2),
        now(),
        row.get("id"));
    var event =
        jdbc.queryForMap(
            "SELECT a.application_no,n.type FROM notification n JOIN application a ON a.id=n.application_id WHERE n.id=?",
            row.get("notification_id"));
    return new Claim(
        row.get("id").toString(),
        token,
        row.get("recipient_email_snapshot").toString(),
        event.get("application_no").toString(),
        event.get("type").toString(),
        attempts + 1);
  }

  public static long retryMinutes(long attempt) {
    return attempt <= 1 ? 1 : attempt == 2 ? 5 : 30;
  }

  @Scheduled(fixedDelayString = "${app.notifications.reminder-delay-ms:60000}")
  public void scanReminders() {
    if (!enter()) return;
    try {
      var candidates =
          jdbc.queryForList(
              "SELECT n.id,n.assignment_version,fi.application_id FROM instance_node n JOIN flow_instance fi ON fi.id=n.instance_id JOIN application a ON a.id=fi.application_id WHERE n.status='PENDING' AND n.due_at<=? AND a.status='IN_REVIEW' AND NOT EXISTS(SELECT 1 FROM reminder_record r WHERE r.node_id=n.id AND r.assignment_version=n.assignment_version AND r.trigger_type='OVERDUE') ORDER BY n.due_at,n.id LIMIT 100",
              now());
      for (var candidate : candidates) {
        synchronized (this) {
          if (paused) break;
        }
        try {
          tx.execute(
              s -> {
                remind(candidate);
                return null;
              });
        } catch (RuntimeException ex) {
          LOG.warn("Notification reminder transaction unavailable");
        }
      }
    } catch (RuntimeException ex) {
      LOG.warn("Notification reminder scan unavailable");
    } finally {
      leave();
    }
  }

  private void remind(Map<String, Object> candidate) {
    var apps =
        jdbc.queryForList(
            "SELECT id,status FROM application WHERE id=? FOR UPDATE",
            candidate.get("application_id"));
    if (apps.isEmpty() || !"IN_REVIEW".equals(apps.get(0).get("status"))) return;
    var nodes =
        jdbc.queryForList(
            "SELECT n.* FROM instance_node n JOIN flow_instance fi ON fi.id=n.instance_id WHERE n.id=? AND fi.application_id=? AND n.status='PENDING' AND n.assignment_version=? AND n.due_at<=?",
            candidate.get("id"),
            candidate.get("application_id"),
            candidate.get("assignment_version"),
            now());
    if (nodes.isEmpty()) return;
    var node = nodes.get(0);
    if (!jdbc.queryForList(
            "SELECT id FROM reminder_record WHERE node_id=? AND assignment_version=? AND trigger_type='OVERDUE'",
            node.get("id"),
            node.get("assignment_version"))
        .isEmpty()) return;
    jdbc.update(
        "INSERT INTO reminder_record(node_id,assignment_version,trigger_type,created_at) VALUES (?,?,'OVERDUE',?)",
        node.get("id"),
        node.get("assignment_version"),
        now());
    delivery.enqueue(
        candidate.get("application_id").toString(),
        "reminder:" + node.get("id") + ":" + node.get("assignment_version"),
        Map.of(node.get("approver_id").toString(), "OVERDUE"));
  }

  /** Independent repair only: never called from a business/application-lock transaction. */
  @Scheduled(fixedDelayString = "${app.notifications.inbox-repair-delay-ms:60000}")
  public void repairInboxes() {
    if (!enter()) return;
    try {
      tx.execute(
          s -> {
            jdbc.update(
                "INSERT IGNORE INTO inbox_state(user_id,last_delivery_seq,revision,updated_at) SELECT u.id,COALESCE((SELECT MAX(n.delivery_seq) FROM notification n WHERE n.recipient_id=u.id),0),(SELECT COUNT(*) FROM notification n WHERE n.recipient_id=u.id),? FROM `user` u WHERE NOT EXISTS(SELECT 1 FROM inbox_state b WHERE b.user_id=u.id) ORDER BY u.id",
                now());
            return null;
          });
    } catch (RuntimeException ex) {
      LOG.warn("Notification inbox repair unavailable");
    } finally {
      leave();
    }
  }

  private LocalDateTime now() {
    return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
  }

  private record Claim(
      String id, String token, String email, String applicationNo, String event, long attempt) {}
}
