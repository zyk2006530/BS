package cn.edu.approval.statistics;

import cn.edu.approval.common.BusinessAccess;
import cn.edu.approval.identity.AuthFailure;
import cn.edu.approval.identity.AuthPrincipal;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

/** Aggregate permission is deliberately independent of every body-reading source. */
@Service
@Profile("db & !migrate")
public class StatisticsService {
  private static final List<String> TYPES =
      List.of("PURCHASE", "TRAVEL", "REIMBURSEMENT", "CUSTOM");
  private static final List<String> STATES =
      List.of("IN_REVIEW", "APPROVED", "REJECTED", "WITHDRAWN");
  private final JdbcTemplate jdbc;
  private final BusinessAccess access;
  private final Clock clock;
  private final TransactionTemplate tx;

  public StatisticsService(
      JdbcTemplate jdbc, BusinessAccess access, Clock clock, PlatformTransactionManager manager) {
    this.jdbc = jdbc;
    this.access = access;
    this.clock = clock;
    tx = new TransactionTemplate(manager);
    tx.setReadOnly(true);
    tx.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
  }

  public Map<String, Object> get(AuthPrincipal actor, Map<String, String> filters) {
    if (!Set.of("scope", "departmentId", "submittedFrom", "submittedTo")
        .containsAll(filters.keySet())) throw invalid();
    String scope = filters.getOrDefault("scope", "PERSONAL");
    if (!Set.of("PERSONAL", "DEPARTMENT", "ENTERPRISE").contains(scope)) throw invalid();
    if (!scope.equals("DEPARTMENT") && filters.containsKey("departmentId")) throw invalid();
    LocalDateTime from = boundary(filters.get("submittedFrom"));
    LocalDateTime to = boundary(filters.get("submittedTo"));
    if (from != null && to != null && !from.isBefore(to)) throw invalid();
    if (filters.containsKey("departmentId")) id(filters.get("departmentId"));
    try {
      return tx.execute(ignored -> aggregate(actor, filters, scope, from, to));
    } catch (DataAccessException | TransactionException ex) {
      throw new AuthFailure(503, "DATABASE_UNAVAILABLE", 0);
    }
  }

  private Map<String, Object> aggregate(
      AuthPrincipal actor,
      Map<String, String> filters,
      String scope,
      LocalDateTime from,
      LocalDateTime to) {
    var user = access.requireActive(actor);
    LocalDateTime now = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    List<Object> args = new ArrayList<>();
    StringBuilder where = new StringBuilder(" WHERE a.status<>'DRAFT'");
    String department = null;
    if (scope.equals("PERSONAL")) {
      where.append(" AND a.applicant_id=?");
      args.add(actor.userId());
    } else if (scope.equals("DEPARTMENT")) {
      department = filters.getOrDefault("departmentId", String.valueOf(user.get("department_id")));
      id(department);
      if (!access.hasAbility(actor, "STATISTICS", department)) throw forbidden();
      where.append(" AND a.dept_id=?");
      args.add(department);
    } else {
      Long grants =
          jdbc.queryForObject(
              "SELECT COUNT(*) FROM data_grant WHERE user_id=? AND ability='STATISTICS' AND scope='ENTERPRISE' AND revoked_at IS NULL AND valid_from<=? AND valid_until>?",
              Long.class,
              actor.userId(),
              now,
              now);
      if (grants == null || grants == 0) throw forbidden();
    }
    if (from != null) {
      where.append(" AND a.submitted_at>=?");
      args.add(from);
    }
    if (to != null) {
      where.append(" AND a.submitted_at<?");
      args.add(to);
    }
    var rows =
        jdbc.queryForList(
            "SELECT a.type,a.status,COUNT(*) total,COALESCE(SUM(CASE WHEN a.status='APPROVED' AND a.type<>'CUSTOM' THEN a.amount ELSE 0 END),0) approved_amount FROM application a"
                + where
                + " GROUP BY a.type,a.status",
            args.toArray());
    Map<String, String> statuses = zeros(STATES);
    Map<String, String> types = zeros(TYPES);
    Map<String, Map<String, String>> distribution = new LinkedHashMap<>();
    TYPES.forEach(type -> distribution.put(type, zeros(STATES)));
    Map<String, BigDecimal> money = new LinkedHashMap<>();
    TYPES.forEach(type -> money.put(type, BigDecimal.ZERO));
    BigInteger total = BigInteger.ZERO;
    for (var row : rows) {
      String type = row.get("type").toString(), state = row.get("status").toString();
      BigInteger count = new BigInteger(row.get("total").toString());
      total = total.add(count);
      statuses.put(state, new BigInteger(statuses.get(state)).add(count).toString());
      types.put(type, new BigInteger(types.get(type)).add(count).toString());
      distribution.get(type).put(state, count.toString());
      if (!type.equals("CUSTOM"))
        money.put(type, money.get(type).add(new BigDecimal(row.get("approved_amount").toString())));
    }
    // These are always this user's present work stock, not other people's private drafts.
    String drafts =
        count(
            "SELECT COUNT(*) FROM application WHERE applicant_id=? AND status='DRAFT'",
            actor.userId());
    String pending =
        count(
            "SELECT COUNT(*) FROM instance_node n JOIN flow_instance f ON f.id=n.instance_id JOIN application a ON a.id=f.application_id WHERE n.approver_id=? AND n.status='PENDING' AND a.status='IN_REVIEW'",
            actor.userId());
    String overdue =
        count(
            "SELECT COUNT(*) FROM instance_node n JOIN flow_instance f ON f.id=n.instance_id JOIN application a ON a.id=f.application_id WHERE n.approver_id=? AND n.status='PENDING' AND a.status='IN_REVIEW' AND n.due_at<=?",
            actor.userId(),
            now);
    Map<String, Object> out = new LinkedHashMap<>();
    out.put("scope", scope);
    out.put("departmentId", department);
    out.put("submittedFrom", utc(from));
    out.put("submittedTo", utc(to));
    out.put("submittedTotal", total.toString());
    out.put("statusCounts", statuses);
    out.put("typeCounts", types);
    out.put("typeStatusCounts", distribution);
    out.put(
        "approvedAmounts",
        Map.of(
            "purchaseExpected",
            amount(money.get("PURCHASE")),
            "travelBudget",
            amount(money.get("TRAVEL")),
            "reimbursement",
            amount(money.get("REIMBURSEMENT"))));
    out.put(
        "current", Map.of("draftCount", drafts, "pendingCount", pending, "overdueCount", overdue));
    out.put("canDrillDown", false);
    out.put(
        "summary",
        "按提交时间左闭右开、提交部门快照及当前状态统计；仅通过冻结金额，采购预计、差旅预算、报销额分别列示，自定义仅计数量。当前草稿、待办、超时仅为本人实时存量，不受提交区间影响；统计不授予正文权限。");
    return out;
  }

  static LocalDateTime boundary(String value) {
    if (value == null) return null;
    try {
      LocalDateTime utc;
      if (value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}"))
        utc =
            LocalDate.parse(value)
                .atStartOfDay(ZoneId.of("Asia/Shanghai"))
                .withZoneSameInstant(ZoneOffset.UTC)
                .toLocalDateTime();
      else
        utc = OffsetDateTime.parse(value).withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime();
      // MySQL DATETIME(6) cannot represent arbitrary ISO years or sub-microsecond boundaries.
      if (utc.getYear() < 1000 || utc.getYear() > 9999 || utc.getNano() % 1000 != 0)
        throw invalid();
      return utc;
    } catch (java.time.DateTimeException ex) {
      throw invalid();
    }
  }

  private static void id(String value) {
    if (value == null
        || !value.matches("[1-9][0-9]{0,19}")
        || new BigInteger(value).compareTo(new BigInteger("18446744073709551615")) > 0)
      throw invalid();
  }

  private String count(String sql, Object... args) {
    Long count = jdbc.queryForObject(sql, Long.class, args);
    return Long.toString(count == null ? 0 : count);
  }

  private static Map<String, String> zeros(List<String> keys) {
    Map<String, String> out = new LinkedHashMap<>();
    keys.forEach(key -> out.put(key, "0"));
    return out;
  }

  private static String amount(BigDecimal amount) {
    return amount.setScale(2).toPlainString();
  }

  private static String utc(LocalDateTime value) {
    return value == null ? null : value.toInstant(ZoneOffset.UTC).toString();
  }

  private static AuthFailure invalid() {
    return new AuthFailure(400, "INVALID_STATISTICS_INPUT", 0);
  }

  private static AuthFailure forbidden() {
    return new AuthFailure(403, "STATISTICS_FORBIDDEN", 0);
  }
}
