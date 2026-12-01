package cn.edu.approval.custom;

import cn.edu.approval.common.BusinessAccess;
import cn.edu.approval.identity.AuthFailure;
import cn.edu.approval.identity.AuthPrincipal;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

/** Configuration-serialized template administration with immutable publication history. */
@Service
@Profile("db & !migrate")
public class TemplateService {
  private final JdbcTemplate jdbc;
  private final BusinessAccess access;
  private final ObjectMapper mapper;
  private final CustomSchemaValidator validator;
  private final CustomFormService forms;
  private final Clock clock;
  private final TransactionTemplate tx;

  public TemplateService(
      JdbcTemplate jdbc,
      BusinessAccess access,
      ObjectMapper mapper,
      CustomSchemaValidator validator,
      CustomFormService forms,
      Clock clock,
      PlatformTransactionManager manager) {
    this.jdbc = jdbc;
    this.access = access;
    this.mapper = mapper;
    this.validator = validator;
    this.forms = forms;
    this.clock = clock;
    tx = new TransactionTemplate(manager);
    tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
  }

  public Map<String, Object> list(AuthPrincipal p, boolean admin) {
    if (admin) access.requireAdmin(p);
    else access.requireActive(p);
    List<Map<String, Object>> items = new ArrayList<>();
    String sql = "SELECT t.* FROM flow_template t";
    List<Map<String, Object>> rows =
        admin
            ? jdbc.queryForList(sql + " ORDER BY t.id DESC LIMIT 1000")
            : jdbc.queryForList(
                sql
                    + " JOIN template_department td ON td.template_id=t.id JOIN `user` u ON u.department_id=td.department_id JOIN department d ON d.id=td.department_id WHERE u.id=? AND t.enabled=1 AND d.enabled=1 ORDER BY t.id DESC LIMIT 1000",
                p.userId());
    rows.forEach(row -> items.add(view(row, admin)));
    return Map.of("items", items, "total", Integer.toString(items.size()));
  }

  public Map<String, Object> detail(AuthPrincipal p, String id) {
    access.requireAdmin(p);
    return view(template(id), true);
  }

  public CustomFormService.VersionDefinition version(
      AuthPrincipal p, String templateId, String versionId) {
    access.requireActive(p);
    CustomFormService.VersionDefinition version = forms.getVersion(versionId);
    if (!version.templateId().equals(templateId)) throw new AuthFailure(404, "NOT_FOUND", 0);
    var user = access.requireActive(p);
    Long allowed =
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM flow_template t JOIN template_department td ON td.template_id=t.id JOIN department d ON d.id=td.department_id WHERE t.id=? AND t.enabled=1 AND d.enabled=1 AND td.department_id=?",
            Long.class,
            templateId,
            user.get("department_id"));
    if (allowed == null || allowed == 0) {
      Long own =
          jdbc.queryForObject(
              "SELECT COUNT(*) FROM application WHERE applicant_id=? AND template_version_id=?",
              Long.class,
              p.userId(),
              versionId);
      if (own == null || own == 0) throw new AuthFailure(404, "NOT_FOUND", 0);
    }
    return version;
  }

  public Map<String, Object> create(AuthPrincipal p, JsonNode body, String requestId) {
    CustomSchemaValidator.keys(
        body,
        Set.of(
            "code",
            "name",
            "description",
            "departmentIds",
            "definition",
            "expectedConfigVersion",
            "reason"),
        "body");
    return mutate(
        p,
        body,
        () -> {
          String code = CustomSchemaValidator.text(body.path("code"), 64, true, "code");
          if (!code.matches("[A-Za-z][A-Za-z0-9_]{0,63}"))
            CustomSchemaValidator.fail("code", "Invalid template code");
          String name = CustomSchemaValidator.text(body.path("name"), 80, true, "name");
          String description =
              CustomSchemaValidator.text(body.path("description"), 2000, false, "description");
          ObjectNode definition = validator.validateDefinition(body.path("definition"));
          List<String> departments = departments(body);
          jdbc.update(
              "INSERT INTO flow_template(code,name,description,draft_definition,created_at,updated_at) VALUES (?,?,?,?,?,?)",
              code,
              name,
              description,
              json(definition),
              now(),
              now());
          String id = jdbc.queryForObject("SELECT CAST(LAST_INSERT_ID() AS CHAR)", String.class);
          saveDepartments(id, departments);
          audit(
              p,
              id,
              "TEMPLATE_CREATE",
              null,
              Map.of("name", name, "rowVersion", "1"),
              body,
              requestId);
          return result(id);
        });
  }

  public Map<String, Object> save(AuthPrincipal p, String id, JsonNode body, String requestId) {
    CustomSchemaValidator.keys(
        body,
        Set.of(
            "name",
            "description",
            "departmentIds",
            "definition",
            "expectedVersion",
            "expectedConfigVersion",
            "reason"),
        "body");
    return mutate(
        p,
        body,
        () -> {
          var previous = template(id);
          checkVersion(previous.get("row_version"), body.path("expectedVersion"));
          String name = CustomSchemaValidator.text(body.path("name"), 80, true, "name");
          String description =
              CustomSchemaValidator.text(body.path("description"), 2000, false, "description");
          ObjectNode definition = validator.validateDefinition(body.path("definition"));
          List<String> departments = departments(body);
          if (Boolean.TRUE.equals(previous.get("enabled"))
              || "1".equals(previous.get("enabled").toString())) {
            validatePeople(
                forms.getVersion(previous.get("current_version_id").toString()).definition(),
                departments);
          }
          jdbc.update(
              "UPDATE flow_template SET name=?,description=?,draft_definition=?,row_version=row_version+1,updated_at=? WHERE id=?",
              name,
              description,
              json(definition),
              now(),
              id);
          saveDepartments(id, departments);
          audit(p, id, "TEMPLATE_SAVE", summary(previous), Map.of("name", name), body, requestId);
          return result(id);
        });
  }

  public Map<String, Object> action(
      AuthPrincipal p, String id, String action, JsonNode body, String requestId) {
    CustomSchemaValidator.keys(
        body, Set.of("expectedVersion", "expectedConfigVersion", "reason"), "body");
    return mutate(
        p,
        body,
        () -> {
          var previous = template(id);
          checkVersion(previous.get("row_version"), body.path("expectedVersion"));
          String versionId = null;
          if (action.equals("publish")) {
            JsonNode definition =
                validator.validateDefinition(parse(previous.get("draft_definition")));
            List<String> departments = departmentIds(id);
            if (departments.isEmpty())
              CustomSchemaValidator.fail("departmentIds", "Applicable departments required");
            validatePeople(definition, departments);
            jdbc.update(
                "INSERT INTO template_version(template_id,version_no,schema_version,definition,published_by,published_at) SELECT ?,COALESCE(MAX(version_no),0)+1,1,?,?,? FROM template_version WHERE template_id=?",
                id,
                json(definition),
                p.userId(),
                now(),
                id);
            versionId = jdbc.queryForObject("SELECT CAST(LAST_INSERT_ID() AS CHAR)", String.class);
            jdbc.update(
                "UPDATE flow_template SET current_version_id=?,enabled=1,row_version=row_version+1,updated_at=? WHERE id=?",
                versionId,
                now(),
                id);
          } else if (action.equals("enable")) {
            if (previous.get("current_version_id") == null)
              throw new AuthFailure(409, "TEMPLATE_NOT_PUBLISHED", 0);
            var definition = forms.getVersion(previous.get("current_version_id").toString());
            List<String> departments = departmentIds(id);
            if (departments.isEmpty())
              CustomSchemaValidator.fail("departmentIds", "Applicable departments required");
            validatePeople(definition.definition(), departments);
            jdbc.update(
                "UPDATE flow_template SET enabled=1,row_version=row_version+1,updated_at=? WHERE id=?",
                now(),
                id);
          } else if (action.equals("disable")) {
            jdbc.update(
                "UPDATE flow_template SET enabled=0,row_version=row_version+1,updated_at=? WHERE id=?",
                now(),
                id);
          } else throw new AuthFailure(404, "NOT_FOUND", 0);
          audit(
              p,
              id,
              "TEMPLATE_" + action.toUpperCase(java.util.Locale.ROOT),
              summary(previous),
              summary(template(id)),
              body,
              requestId);
          Map<String, Object> result = result(id);
          if (versionId != null) result.put("versionId", versionId);
          return result;
        });
  }

  void validatePeople(JsonNode definition, List<String> departments) {
    boolean departmentHead = false;
    for (JsonNode node : definition.path("nodes")) {
      if (node.path("kind").asText().equals("USER")) {
        String id = node.path("userId").asText();
        Long valid =
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM `user` u WHERE u.id=? AND u.status='ACTIVE' AND u.must_change_password=0 AND EXISTS (SELECT 1 FROM user_role ur JOIN role r ON r.id=ur.role_id WHERE ur.user_id=u.id AND r.code IN ('DEPT_HEAD','FINANCE_APPROVER','ENTERPRISE_HEAD'))",
                Long.class,
                id);
        if (valid == null || valid == 0)
          CustomSchemaValidator.fail(
              "definition.nodes.userId",
              "Approver must be active with an approval role and no required password change");
      } else if (node.path("kind").asText().equals("DEPARTMENT_HEAD")) departmentHead = true;
    }
    if (!departmentHead) return;
    var policies =
        jdbc.queryForList(
            "SELECT p.definition FROM system_config c JOIN policy_version p ON p.id=c.active_policy_id WHERE c.id=1 AND p.published_at IS NOT NULL");
    if (policies.size() != 1)
      CustomSchemaValidator.fail("definition.nodes", "Published approval policy required");
    JsonNode policy = parse(policies.get(0).get("definition"));
    for (String department : departments) {
      var managers =
          jdbc.queryForList(
              "SELECT d.manager_user_id FROM department d JOIN `user` u ON u.id=d.manager_user_id WHERE d.id=? AND d.enabled=1 AND u.status='ACTIVE' AND u.must_change_password=0 AND u.department_id=d.id AND EXISTS (SELECT 1 FROM user_role ur JOIN role r ON r.id=ur.role_id WHERE ur.user_id=u.id AND r.code='DEPT_HEAD')",
              department);
      if (managers.size() != 1)
        CustomSchemaValidator.fail(
            "definition.nodes", "Applicable department requires an eligible department head");
      JsonNode configured = null;
      for (JsonNode candidate : policy.path("departments")) {
        if (department.equals(candidate.path("departmentId").asText())) {
          if (configured != null)
            CustomSchemaValidator.fail(
                "definition.nodes", "Duplicate department backup configuration");
          configured = candidate;
        }
      }
      if (configured == null)
        CustomSchemaValidator.fail(
            "definition.nodes", "Applicable department requires a configured backup");
      String backup =
          CustomSchemaValidator.id(
              configured.path("backupUserId"), "definition.nodes.backupUserId");
      if (backup.equals(managers.get(0).get("manager_user_id").toString()))
        CustomSchemaValidator.fail("definition.nodes", "Department primary and backup must differ");
      Long valid =
          jdbc.queryForObject(
              "SELECT COUNT(*) FROM `user` u WHERE u.id=? AND u.department_id=? AND u.status='ACTIVE' AND u.must_change_password=0 AND EXISTS (SELECT 1 FROM user_role ur JOIN role r ON r.id=ur.role_id WHERE ur.user_id=u.id AND r.code='DEPT_HEAD')",
              Long.class,
              backup,
              department);
      if (valid == null || valid == 0)
        CustomSchemaValidator.fail(
            "definition.nodes",
            "Applicable department requires an eligible backup department head");
    }
  }

  private Map<String, Object> mutate(
      AuthPrincipal p, JsonNode body, Supplier<Map<String, Object>> work) {
    try {
      return tx.execute(
          status -> {
            jdbc.queryForMap("SELECT * FROM system_config WHERE id=1 FOR UPDATE");
            access.requireAdmin(p);
            checkVersion(
                jdbc.queryForObject(
                    "SELECT row_version FROM system_config WHERE id=1", String.class),
                body.path("expectedConfigVersion"));
            CustomSchemaValidator.text(body.path("reason"), 2000, true, "reason");
            Map<String, Object> result = work.get();
            jdbc.update(
                "UPDATE system_config SET row_version=row_version+1,updated_at=? WHERE id=1",
                now());
            result.put(
                "configVersion",
                jdbc.queryForObject(
                    "SELECT CAST(row_version AS CHAR) FROM system_config WHERE id=1",
                    String.class));
            return result;
          });
    } catch (DuplicateKeyException ex) {
      throw new AuthFailure(409, "TEMPLATE_CONFLICT", 0);
    } catch (DataAccessException | TransactionException ex) {
      throw new AuthFailure(503, "DATABASE_RETRY_REQUIRED", 0);
    }
  }

  private List<String> departments(JsonNode body) {
    JsonNode ids = body.path("departmentIds");
    if (!ids.isArray() || ids.isEmpty() || ids.size() > 100)
      CustomSchemaValidator.fail("departmentIds", "Expected 1 to 100 departments");
    Set<String> result = new LinkedHashSet<>();
    for (JsonNode node : ids) {
      String id = CustomSchemaValidator.id(node, "departmentIds");
      if (!result.add(id)) CustomSchemaValidator.fail("departmentIds", "Duplicate department");
      Long active =
          jdbc.queryForObject(
              "SELECT COUNT(*) FROM department WHERE id=? AND enabled=1", Long.class, id);
      if (active == null || active == 0)
        CustomSchemaValidator.fail("departmentIds", "Department is unavailable");
    }
    return List.copyOf(result);
  }

  private void saveDepartments(String id, List<String> departments) {
    jdbc.update("DELETE FROM template_department WHERE template_id=?", id);
    for (String department : departments)
      jdbc.update(
          "INSERT INTO template_department(template_id,department_id) VALUES (?,?)",
          id,
          department);
  }

  private List<String> departmentIds(String id) {
    return jdbc.queryForList(
        "SELECT CAST(department_id AS CHAR) FROM template_department WHERE template_id=? ORDER BY department_id",
        String.class,
        id);
  }

  private Map<String, Object> template(String id) {
    CustomFormService.identifier(id);
    var rows = jdbc.queryForList("SELECT * FROM flow_template WHERE id=?", id);
    if (rows.isEmpty()) throw new AuthFailure(404, "NOT_FOUND", 0);
    return rows.get(0);
  }

  private Map<String, Object> view(Map<String, Object> row, boolean admin) {
    Map<String, Object> result = new LinkedHashMap<>();
    String id = row.get("id").toString();
    result.put("id", id);
    result.put("code", row.get("code"));
    result.put("name", row.get("name"));
    result.put("description", row.get("description"));
    result.put(
        "enabled",
        Boolean.TRUE.equals(row.get("enabled")) || "1".equals(row.get("enabled").toString()));
    result.put("rowVersion", row.get("row_version").toString());
    result.put(
        "currentVersionId",
        row.get("current_version_id") == null ? null : row.get("current_version_id").toString());
    result.put("departmentIds", departmentIds(id));
    if (admin) result.put("draftDefinition", parse(row.get("draft_definition")));
    return result;
  }

  private Map<String, Object> result(String id) {
    return new LinkedHashMap<>(view(template(id), true));
  }

  private static void checkVersion(Object actual, JsonNode expected) {
    String value = CustomSchemaValidator.id(expected, "expectedVersion");
    if (!actual.toString().equals(value)) throw new AuthFailure(409, "VERSION_CONFLICT", 0);
    if (value.equals("18446744073709551615")) throw new AuthFailure(409, "VERSION_EXHAUSTED", 0);
  }

  private Map<String, Object> summary(Map<String, Object> row) {
    Map<String, Object> result = new LinkedHashMap<>();
    for (String key : List.of("name", "enabled", "row_version", "current_version_id"))
      result.put(key, row.get(key));
    return result;
  }

  private void audit(
      AuthPrincipal p,
      String id,
      String action,
      Object before,
      Object after,
      JsonNode body,
      String requestId) {
    jdbc.update(
        "INSERT INTO audit_record(actor_id,target_type,target_id,action,before_values,after_values,reason,request_id,created_at) VALUES (?,'TEMPLATE',?,?,?,?,?,?,?)",
        p.userId(),
        id,
        action,
        before == null ? null : json(before),
        json(after),
        body.path("reason").asText(),
        requestId,
        now());
  }

  private String json(Object value) {
    try {
      return mapper.writeValueAsString(value);
    } catch (JsonProcessingException ex) {
      throw new IllegalStateException("Cannot serialize template metadata", ex);
    }
  }

  private JsonNode parse(Object value) {
    try {
      return mapper.readTree(value.toString());
    } catch (JsonProcessingException ex) {
      throw new AuthFailure(503, "TEMPLATE_UNAVAILABLE", 0);
    }
  }

  private LocalDateTime now() {
    return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
  }
}
