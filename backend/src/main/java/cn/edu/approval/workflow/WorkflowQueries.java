package cn.edu.approval.workflow;

import static cn.edu.approval.workflow.WorkflowInput.id;
import static cn.edu.approval.workflow.WorkflowInput.invalid;
import static cn.edu.approval.workflow.WorkflowInput.key;
import static cn.edu.approval.workflow.WorkflowInput.string;
import static cn.edu.approval.workflow.WorkflowInput.unavailable;
import static cn.edu.approval.workflow.WorkflowInput.utc;

import cn.edu.approval.common.BusinessAccess;
import cn.edu.approval.identity.AuthPrincipal;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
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

@Service
@Profile("db & !migrate")
public class WorkflowQueries {
  private final JdbcTemplate jdbc;
  private final BusinessAccess access;
  private final TransactionTemplate tx;

  public WorkflowQueries(
      JdbcTemplate jdbc, BusinessAccess access, PlatformTransactionManager manager) {
    this.jdbc = jdbc;
    this.access = access;
    tx = new TransactionTemplate(manager);
    tx.setReadOnly(true);
    tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
  }

  public Map<String, Object> list(
      AuthPrincipal actor, boolean handled, Map<String, String> filters) {
    if (!Set.of(
            "page",
            "pageSize",
            "type",
            "status",
            "keyword",
            "departmentId",
            "submittedFrom",
            "submittedTo")
        .containsAll(filters.keySet())) throw invalid();
    int page = page(filters.getOrDefault("page", "1"), Integer.MAX_VALUE),
        size = page(filters.getOrDefault("pageSize", "20"), 100);
    try {
      return tx.execute(
          s -> {
            access.requireActive(actor);
            List<Object> args = new ArrayList<>();
            String source;
            if (handled) {
              source =
                  " JOIN (SELECT application_id,MAX(created_at) handled_at FROM approval_record WHERE actor_id=? AND action IN ('APPROVE','REJECT') GROUP BY application_id) h ON h.application_id=a.id";
              args.add(actor.userId());
            } else {
              source =
                  " JOIN flow_instance fi ON fi.application_id=a.id JOIN instance_node n ON n.instance_id=fi.id AND n.status='PENDING' AND n.approver_id=?";
              args.add(actor.userId());
            }
            var scope = access.readScope(actor, "a");
            StringBuilder where = new StringBuilder(" WHERE (").append(scope.sql()).append(")");
            args.addAll(scope.args());
            if (!handled) where.append(" AND a.status='IN_REVIEW'");
            for (String field : List.of("type", "status"))
              if (filters.containsKey(field)) {
                String value = filters.get(field);
                Set<String> legal =
                    field.equals("type")
                        ? Set.of("PURCHASE", "TRAVEL", "REIMBURSEMENT", "CUSTOM")
                        : Set.of("DRAFT", "IN_REVIEW", "APPROVED", "REJECTED", "WITHDRAWN");
                if (!legal.contains(value)) throw invalid();
                where.append(" AND a.").append(field).append("=?");
                args.add(value);
              }
            if (filters.containsKey("departmentId")) {
              where.append(" AND a.dept_id=?");
              args.add(id(filters.get("departmentId")));
            }
            if (filters.containsKey("keyword")) {
              String keyword = filters.get("keyword");
              if (keyword.codePointCount(0, keyword.length()) > 100) throw invalid();
              String pattern =
                  "%" + keyword.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
              where.append(
                  " AND (a.title LIKE ? ESCAPE '!' OR a.application_no LIKE ? ESCAPE '!')");
              args.add(pattern);
              args.add(pattern);
            }
            java.time.LocalDateTime from = null, to = null;
            for (String key : List.of("submittedFrom", "submittedTo"))
              if (filters.containsKey(key)) {
                java.time.LocalDateTime boundary;
                try {
                  boundary =
                      OffsetDateTime.parse(filters.get(key))
                          .withOffsetSameInstant(ZoneOffset.UTC)
                          .toLocalDateTime();
                } catch (java.time.DateTimeException ex) {
                  throw invalid();
                }
                where.append(
                    key.equals("submittedFrom")
                        ? " AND a.submitted_at>=?"
                        : " AND a.submitted_at<?");
                args.add(boundary);
                if (key.equals("submittedFrom")) from = boundary;
                else to = boundary;
              }
            if (from != null && to != null && !to.isAfter(from)) throw invalid();
            Long count =
                jdbc.queryForObject(
                    "SELECT COUNT(*) FROM application a" + source + where,
                    Long.class,
                    args.toArray());
            args.add(size);
            args.add(((long) page - 1) * size);
            String extra =
                handled
                    ? ",h.handled_at"
                    : ",CAST(n.id AS CHAR) nodeId,CAST(n.assignment_version AS CHAR) assignmentVersion,n.activated_at,n.due_at";
            String order =
                handled ? "h.handled_at DESC,a.id DESC" : "n.activated_at DESC,n.id DESC";
            var items =
                jdbc
                    .queryForList(
                        "SELECT a.*"
                            + extra
                            + " FROM application a"
                            + source
                            + where
                            + " ORDER BY "
                            + order
                            + " LIMIT ? OFFSET ?",
                        args.toArray())
                    .stream()
                    .map(r -> summary(r, handled))
                    .toList();
            return Map.of(
                "items", items, "total", String.valueOf(count), "page", page, "pageSize", size);
          });
    } catch (DataAccessException | TransactionException ex) {
      throw unavailable();
    }
  }

  private Map<String, Object> summary(Map<String, Object> row, boolean handled) {
    var result = new LinkedHashMap<String, Object>();
    for (String key : List.of("id", "type", "status", "title")) result.put(key, string(row, key));
    result.put("rowVersion", string(row, "row_version"));
    result.put("applicationNo", row.get("application_no"));
    result.put(
        "amount",
        row.get("amount") == null
            ? null
            : new BigDecimal(row.get("amount").toString()).setScale(2).toPlainString());
    result.put("submittedAt", utc(row.get("submitted_at")));
    if (handled) result.put("handledAt", utc(row.get("handled_at")));
    else {
      result.put("nodeId", row.get("nodeId"));
      result.put("assignmentVersion", row.get("assignmentVersion"));
      result.put("activatedAt", utc(row.get("activated_at")));
      result.put("dueAt", utc(row.get("due_at")));
    }
    return result;
  }

  private static int page(String value, int maximum) {
    try {
      if (!value.matches("[1-9][0-9]{0,9}")) throw invalid();
      int number = Integer.parseInt(value);
      if (number > maximum) throw invalid();
      return number;
    } catch (NumberFormatException ex) {
      throw invalid();
    }
  }
}
