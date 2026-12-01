package cn.edu.approval.notification;

import cn.edu.approval.common.BusinessAccess;
import cn.edu.approval.identity.AuthFailure;
import cn.edu.approval.identity.AuthPrincipal;
import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@Profile("db & !migrate")
public class NotificationService {
  private final JdbcTemplate jdbc;
  private final BusinessAccess access;
  private final ReadBoundary boundaries;
  private final Clock clock;
  private final TransactionTemplate readTx;
  private final TransactionTemplate writeTx;

  public NotificationService(
      JdbcTemplate jdbc,
      BusinessAccess access,
      ReadBoundary boundaries,
      Clock clock,
      PlatformTransactionManager manager) {
    this.jdbc = jdbc;
    this.access = access;
    this.boundaries = boundaries;
    this.clock = clock;
    readTx = new TransactionTemplate(manager);
    readTx.setReadOnly(true);
    readTx.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    writeTx = new TransactionTemplate(manager);
    writeTx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
  }

  public Map<String, Object> sync(AuthPrincipal actor, Map<String, String> filters) {
    fields(filters, Set.of("inboxRevision"));
    String revision = filters.get("inboxRevision");
    if (revision != null) number(revision, true);
    return readTx.execute(
        s -> {
          access.requireActive(actor);
          return summary(actor.userId(), revision);
        });
  }

  public Map<String, Object> list(AuthPrincipal actor, Map<String, String> filters) {
    fields(filters, Set.of("page", "pageSize", "unreadOnly"));
    int page = page(filters, "page", 1, 1000000), size = page(filters, "pageSize", 20, 100);
    String unread = filters.getOrDefault("unreadOnly", "false");
    if (!Set.of("true", "false").contains(unread)) throw invalid();
    return readTx.execute(
        s -> {
          access.requireActive(actor);
          var box = box(actor.userId(), false);
          String where = "recipient_id=?" + ("true".equals(unread) ? " AND read_at IS NULL" : "");
          var rows =
              jdbc.queryForList(
                  "SELECT * FROM notification WHERE "
                      + where
                      + " ORDER BY delivery_seq DESC LIMIT ? OFFSET ?",
                  actor.userId(),
                  size,
                  (page - 1L) * size);
          var items =
              rows.stream()
                  .map(
                      r -> {
                        Map<String, Object> item = new LinkedHashMap<>();
                        item.put("id", r.get("id").toString());
                        item.put("applicationId", r.get("application_id").toString());
                        item.put("deliverySeq", r.get("delivery_seq").toString());
                        item.put("type", r.get("type"));
                        item.put("summary", r.get("summary"));
                        item.put("createdAt", utc(r.get("created_at")));
                        item.put("readAt", utc(r.get("read_at")));
                        return item;
                      })
                  .toList();
          return Map.<String, Object>of(
              "items",
              items,
              "total",
              jdbc.queryForObject(
                      "SELECT COUNT(*) FROM notification WHERE " + where,
                      Long.class,
                      actor.userId())
                  .toString(),
              "page",
              page,
              "pageSize",
              size,
              "readBoundary",
              boundaries.issue(actor.userId(), box.get("last_delivery_seq").toString()));
        });
  }

  public Map<String, Object> read(AuthPrincipal actor, String target, JsonNode body, boolean all) {
    if (body == null || !body.isObject()) throw invalid();
    body.fieldNames()
        .forEachRemaining(
            k -> {
              if (!all || !k.equals("readBoundary")) throw invalid();
            });
    String boundary;
    if (all) {
      if (!body.path("readBoundary").isTextual()) throw invalid();
      boundary = boundaries.verify(body.path("readBoundary").textValue(), actor.userId());
    } else {
      number(target, false);
      boundary = null;
    }
    return writeTx.execute(
        s -> {
          access.requireActive(actor);
          var box = box(actor.userId(), true);
          // A valid token from this inbox cannot ever exceed the current committed delivery
          // sequence.
          if (all
              && new BigInteger(boundary)
                      .compareTo(new BigInteger(box.get("last_delivery_seq").toString()))
                  > 0) throw invalid();
          if (!all
              && jdbc.queryForList(
                      "SELECT id FROM notification WHERE id=? AND recipient_id=?",
                      target,
                      actor.userId())
                  .isEmpty()) throw new AuthFailure(404, "NOT_FOUND", 0);
          int changed =
              all
                  ? jdbc.update(
                      "UPDATE notification SET read_at=? WHERE recipient_id=? AND delivery_seq<=? AND read_at IS NULL",
                      now(),
                      actor.userId(),
                      boundary)
                  : jdbc.update(
                      "UPDATE notification SET read_at=? WHERE recipient_id=? AND id=? AND read_at IS NULL",
                      now(),
                      actor.userId(),
                      target);
          if (changed > 0) {
            if ("18446744073709551615".equals(box.get("revision").toString()))
              throw new AuthFailure(409, "COUNTER_EXHAUSTED", 0);
            jdbc.update(
                "UPDATE inbox_state SET revision=revision+1,updated_at=? WHERE user_id=?",
                now(),
                actor.userId());
          }
          return summary(actor.userId(), null);
        });
  }

  public Map<String, Object> mail(AuthPrincipal actor, Map<String, String> filters) {
    fields(filters, Set.of("page", "pageSize", "status"));
    int page = page(filters, "page", 1, 1000000), size = page(filters, "pageSize", 20, 100);
    String status = filters.get("status");
    if (status != null && !Set.of("PENDING", "PROCESSING", "SENT").contains(status))
      throw invalid();
    return readTx.execute(
        s -> {
          access.requireAdmin(actor);
          String where = status == null ? "1=1" : "status=?";
          Object[] args =
              status == null
                  ? new Object[] {size, (page - 1L) * size}
                  : new Object[] {status, size, (page - 1L) * size};
          var items =
              jdbc
                  .queryForList(
                      "SELECT id,notification_id,status,attempts,next_retry_at,lease_until,last_error,created_at,updated_at FROM mail_delivery WHERE "
                          + where
                          + " ORDER BY id DESC LIMIT ? OFFSET ?",
                      args)
                  .stream()
                  .map(
                      r -> {
                        Map<String, Object> item = new LinkedHashMap<>();
                        item.put("id", r.get("id").toString());
                        item.put("notificationId", r.get("notification_id").toString());
                        item.put("status", r.get("status"));
                        item.put("attempts", r.get("attempts").toString());
                        item.put("nextRetryAt", utc(r.get("next_retry_at")));
                        item.put("leaseUntil", utc(r.get("lease_until")));
                        item.put(
                            "lastError", r.get("last_error") == null ? null : "MAIL_SEND_FAILED");
                        item.put("createdAt", utc(r.get("created_at")));
                        item.put("updatedAt", utc(r.get("updated_at")));
                        return item;
                      })
                  .toList();
          Long total =
              status == null
                  ? jdbc.queryForObject("SELECT COUNT(*) FROM mail_delivery", Long.class)
                  : jdbc.queryForObject(
                      "SELECT COUNT(*) FROM mail_delivery WHERE status=?", Long.class, status);
          return Map.<String, Object>of(
              "items", items, "total", total.toString(), "page", page, "pageSize", size);
        });
  }

  private Map<String, Object> summary(String user, String previous) {
    var box = box(user, false);
    var tasks =
        jdbc.queryForList(
            "SELECT n.id,n.assignment_version,a.row_version FROM instance_node n JOIN flow_instance fi ON fi.id=n.instance_id JOIN application a ON a.id=fi.application_id WHERE n.approver_id=? AND n.status='PENDING' AND a.status='IN_REVIEW' AND a.applicant_id<>? ORDER BY n.id",
            user,
            user);
    return Map.of(
        "inboxRevision",
        box.get("revision").toString(),
        "lastDeliverySeq",
        box.get("last_delivery_seq").toString(),
        "notificationChanged",
        !box.get("revision").toString().equals(previous),
        "unreadCount",
        jdbc.queryForObject(
                "SELECT COUNT(*) FROM notification WHERE recipient_id=? AND read_at IS NULL",
                Long.class,
                user)
            .toString(),
        "pendingCount",
        Integer.toString(tasks.size()),
        "taskDigest",
        taskDigest(tasks),
        "serverTime",
        clock.instant().toString());
  }

  public static String taskDigest(List<Map<String, Object>> tasks) {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      tasks.stream()
          .sorted(java.util.Comparator.comparing(r -> new BigInteger(r.get("id").toString())))
          .forEach(
              r ->
                  digest.update(
                      (r.get("id")
                              + ":"
                              + r.get("assignment_version")
                              + ":"
                              + r.get("row_version")
                              + "\n")
                          .getBytes(StandardCharsets.UTF_8)));
      return HexFormat.of().formatHex(digest.digest());
    } catch (java.security.NoSuchAlgorithmException ex) {
      throw new IllegalStateException(ex);
    }
  }

  private Map<String, Object> box(String user, boolean lock) {
    var rows =
        jdbc.queryForList(
            "SELECT * FROM inbox_state WHERE user_id=?" + (lock ? " FOR UPDATE" : ""), user);
    if (rows.size() != 1) throw new AuthFailure(503, "INBOX_REPAIR_REQUIRED", 0);
    return rows.get(0);
  }

  static String utc(Object value) {
    if (value == null) return null;
    if (value instanceof java.sql.Timestamp stamp)
      return stamp.toLocalDateTime().toInstant(ZoneOffset.UTC).toString();
    if (value instanceof LocalDateTime time) return time.toInstant(ZoneOffset.UTC).toString();
    throw new IllegalStateException("Unsupported database timestamp");
  }

  private LocalDateTime now() {
    return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
  }

  private static void fields(Map<String, String> filters, Set<String> allowed) {
    if (!allowed.containsAll(filters.keySet())) throw invalid();
  }

  private static int page(Map<String, String> filters, String name, int fallback, int max) {
    String value = filters.get(name);
    if (value == null) return fallback;
    try {
      if (!value.matches("[1-9][0-9]{0,6}")) throw invalid();
      int n = Integer.parseInt(value);
      if (n > max) throw invalid();
      return n;
    } catch (NumberFormatException ex) {
      throw invalid();
    }
  }

  private static void number(String value, boolean zero) {
    if (value == null
        || !value.matches(zero ? "0|[1-9][0-9]{0,19}" : "[1-9][0-9]{0,19}")
        || new BigInteger(value).compareTo(new BigInteger("18446744073709551615")) > 0)
      throw invalid();
  }

  private static AuthFailure invalid() {
    return new AuthFailure(400, "INVALID_REQUEST", 0);
  }
}
