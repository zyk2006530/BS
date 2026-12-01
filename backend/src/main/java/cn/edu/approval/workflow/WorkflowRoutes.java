package cn.edu.approval.workflow;

import static cn.edu.approval.workflow.WorkflowInput.fields;
import static cn.edu.approval.workflow.WorkflowInput.id;
import static cn.edu.approval.workflow.WorkflowInput.invalid;
import static cn.edu.approval.workflow.WorkflowInput.key;
import static cn.edu.approval.workflow.WorkflowInput.text;

import cn.edu.approval.identity.AuthFailure;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
@Profile("db & !migrate")
public class WorkflowRoutes {
  private final JdbcTemplate jdbc;
  private final ObjectMapper mapper;

  public WorkflowRoutes(JdbcTemplate jdbc, ObjectMapper mapper) {
    this.jdbc = jdbc;
    this.mapper = mapper;
  }

  public record Node(
      String key, String name, String kind, String approverId, ObjectNode snapshot) {}

  public void validatePolicy(JsonNode p) {
    fields(
        p,
        Set.of(
            "schemaVersion",
            "purchaseThreshold",
            "travelThreshold",
            "reimbursementThreshold",
            "timeoutHours",
            "maxFileBytes",
            "maxFiles",
            "maxTotalBytes",
            "finance",
            "enterprise",
            "departments"));
    if (!p.path("schemaVersion").isInt() || p.path("schemaVersion").intValue() != 1)
      throw invalid();
    for (String k : List.of("purchaseThreshold", "travelThreshold", "reimbursementThreshold"))
      money(text(p, k));
    integer(p, "timeoutHours", 1, 8760);
    integer(p, "maxFiles", 1, 20);
    boundedLong(p, "maxFileBytes", 10485760);
    boundedLong(p, "maxTotalBytes", 104857600);
    pair(p.path("finance"), "FINANCE_APPROVER", null);
    pair(p.path("enterprise"), "ENTERPRISE_HEAD", null);
    // A policy may deliberately retire a department mapping before that department is disabled.
    // Submission still requires a complete, valid pair for its actual current department.
    if (!p.path("departments").isArray()) throw invalid();
    Set<String> departments = new java.util.HashSet<>();
    for (JsonNode d : p.path("departments")) {
      fields(d, Set.of("departmentId", "backupUserId"));
      String dep = id(text(d, "departmentId"));
      if (!departments.add(dep)) throw invalid();
      var rows = jdbc.queryForList("SELECT * FROM department WHERE id=? AND enabled=1", dep);
      if (rows.isEmpty() || rows.get(0).get("manager_user_id") == null) throw routeFailure();
      String primary = rows.get(0).get("manager_user_id").toString();
      String backup = id(text(d, "backupUserId"));
      if (primary.equals(backup)) throw routeFailure();
      person(primary, "DEPT_HEAD", dep);
      assignee(backup, "DEPT_HEAD", dep);
    }
  }

  public List<Node> resolve(
      JsonNode p,
      String applicant,
      String department,
      String type,
      String amount,
      JsonNode customDefinition) {
    List<Node> result = new ArrayList<>();
    if ("CUSTOM".equals(type)) {
      for (JsonNode node : customDefinition.path("nodes")) {
        String kind = text(node, "kind");
        if (kind.equals("DEPARTMENT_HEAD"))
          result.add(department(p, applicant, department, text(node, "key"), text(node, "name")));
        else if (kind.equals("USER")) {
          String target = id(text(node, "userId"));
          if (target.equals(applicant)) throw routeFailure();
          Map<String, Object> user = person(target, "APPROVER", null);
          result.add(
              node(
                  text(node, "key"),
                  text(node, "name"),
                  "USER",
                  target,
                  target,
                  "SPECIFIED",
                  user));
        } else throw invalid();
      }
      if (result.size() < 2) throw routeFailure();
    } else {
      result.add(department(p, applicant, department, "department", "部门审批"));
      result.add(select(p.path("finance"), applicant, "finance", "财务审批", "FINANCE_APPROVER", null));
      String threshold =
          switch (type) {
            case "PURCHASE" -> "purchaseThreshold";
            case "TRAVEL" -> "travelThreshold";
            case "REIMBURSEMENT" -> "reimbursementThreshold";
            default -> throw invalid();
          };
      if (exceeds(amount, text(p, threshold)))
        result.add(
            select(p.path("enterprise"), applicant, "enterprise", "企业审批", "ENTERPRISE_HEAD", null));
    }
    return List.copyOf(result);
  }

  private Node department(
      JsonNode p, String applicant, String department, String key, String name) {
    var rows =
        jdbc.queryForList(
            "SELECT manager_user_id FROM department WHERE id=? AND enabled=1", department);
    if (rows.isEmpty() || rows.get(0).get("manager_user_id") == null) throw routeFailure();
    JsonNode matching = null;
    for (JsonNode d : p.path("departments"))
      if (department.equals(d.path("departmentId").asText())) matching = d;
    if (matching == null) throw routeFailure();
    ObjectNode pair =
        mapper
            .createObjectNode()
            .put("primaryUserId", rows.get(0).get("manager_user_id").toString())
            .put("backupUserId", text(matching, "backupUserId"));
    return select(pair, applicant, key, name, "DEPT_HEAD", department);
  }

  private Node select(
      JsonNode pair, String applicant, String key, String name, String role, String department) {
    pair(pair, role, department);
    String primary = text(pair, "primaryUserId"), backup = text(pair, "backupUserId");
    String chosen = primary.equals(applicant) ? backup : primary;
    if (chosen.equals(applicant)) throw routeFailure();
    return node(
        key,
        name,
        role,
        chosen,
        primary,
        primary.equals(applicant) ? "PRIMARY_IS_APPLICANT" : "PRIMARY",
        assignee(chosen, role, department));
  }

  private Node node(
      String key,
      String name,
      String kind,
      String chosen,
      String primary,
      String reason,
      Map<String, Object> user) {
    ObjectNode snapshot =
        mapper
            .createObjectNode()
            .put("userId", chosen)
            .put("name", user.get("name").toString())
            .put("departmentId", String.valueOf(user.get("department_id")))
            .put("primaryUserId", primary)
            .put("selectionReason", reason);
    return new Node(key, name, kind, chosen, snapshot);
  }

  private void pair(JsonNode p, String role, String department) {
    fields(p, Set.of("primaryUserId", "backupUserId"));
    String a = id(text(p, "primaryUserId")), b = id(text(p, "backupUserId"));
    if (a.equals(b)) throw routeFailure();
    person(a, role, department);
    assignee(b, role, department);
  }

  /** Department substitutes need a current local account, not the manager's exclusive role. */
  public Map<String, Object> assignee(String user, String kind, String department) {
    if ("DEPT_HEAD".equals(kind)) return activePerson(user, id(department));
    return person(user, kind, null);
  }

  private Map<String, Object> activePerson(String user, String department) {
    var rows =
        jdbc.queryForList(
            "SELECT * FROM `user` WHERE id=? AND status='ACTIVE' AND must_change_password=0",
            id(user));
    if (rows.isEmpty()) throw routeFailure();
    Map<String, Object> value = rows.get(0);
    if (department != null && !department.equals(String.valueOf(value.get("department_id"))))
      throw routeFailure();
    return value;
  }

  public Map<String, Object> person(String user, String role, String department) {
    Map<String, Object> value = activePerson(user, department);
    Long count;
    if (role.equals("APPROVER") || role.equals("USER"))
      count =
          jdbc.queryForObject(
              "SELECT COUNT(*) FROM user_role ur JOIN role r ON r.id=ur.role_id WHERE ur.user_id=? AND r.code IN ('DEPT_HEAD','FINANCE_APPROVER','ENTERPRISE_HEAD')",
              Long.class,
              user);
    else
      count =
          jdbc.queryForObject(
              "SELECT COUNT(*) FROM user_role ur JOIN role r ON r.id=ur.role_id WHERE ur.user_id=? AND r.code=?",
              Long.class,
              user,
              role);
    if (count == null || count == 0) throw routeFailure();
    return value;
  }

  public static boolean exceeds(String amount, String threshold) {
    return new BigDecimal(amount).compareTo(new BigDecimal(threshold)) > 0;
  }

  static BigDecimal money(String value) {
    if (!value.matches("(?:0|[1-9][0-9]{0,7})\\.[0-9]{2}")) throw invalid();
    BigDecimal n = new BigDecimal(value);
    if (n.compareTo(new BigDecimal("10000000.00")) > 0) throw invalid();
    return n;
  }

  private static void integer(JsonNode p, String key, int min, int max) {
    if (!p.path(key).isInt() || p.path(key).intValue() < min || p.path(key).intValue() > max)
      throw invalid();
  }

  private static void boundedLong(JsonNode p, String key, long max) {
    String s = text(p, key);
    if (!s.matches("[1-9][0-9]{0,8}") || Long.parseLong(s) > max) throw invalid();
  }

  private static AuthFailure routeFailure() {
    return new AuthFailure(409, "ROUTE_CONFIGURATION_INVALID", 0);
  }
}
