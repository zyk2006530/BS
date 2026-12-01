package cn.edu.approval.workflow;

import cn.edu.approval.identity.AuthFailure;
import cn.edu.approval.organization.ResponsibilityGuard;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.springframework.context.annotation.Primary;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
@Primary
@Profile("db & !migrate")
public class WorkflowResponsibilityGuard implements ResponsibilityGuard {
  private final JdbcTemplate jdbc;
  private final ObjectMapper mapper;

  public WorkflowResponsibilityGuard(JdbcTemplate jdbc, ObjectMapper mapper) {
    this.jdbc = jdbc;
    this.mapper = mapper;
  }

  @Override
  public void requireUserClear(String userId, Object activePolicyId) {
    if (count("SELECT COUNT(*) FROM department WHERE manager_user_id=?", userId) > 0
        || count(
                "SELECT COUNT(*) FROM instance_node n JOIN flow_instance f ON f.id=n.instance_id JOIN application a ON a.id=f.application_id WHERE n.approver_id=? AND a.status='IN_REVIEW' AND n.status IN ('WAITING','PENDING')",
                userId)
            > 0) throw busy();
    if (activePolicyId != null) {
      JsonNode p = policy(activePolicyId);
      for (String key : List.of("finance", "enterprise"))
        if (userId.equals(p.path(key).path("primaryUserId").asText())
            || userId.equals(p.path(key).path("backupUserId").asText())) throw busy();
      for (JsonNode d : p.path("departments"))
        if (userId.equals(d.path("backupUserId").asText())) throw busy();
    }
    if (count(
            "SELECT COUNT(*) FROM flow_template t WHERE t.enabled=1 AND (JSON_SEARCH(t.draft_definition,'one',?,NULL,'$.nodes[*].userId') IS NOT NULL OR EXISTS (SELECT 1 FROM template_version tv WHERE tv.id=t.current_version_id AND JSON_SEARCH(tv.definition,'one',?,NULL,'$.nodes[*].userId') IS NOT NULL))",
            userId,
            userId)
        > 0) throw busy();
  }

  @Override
  public void requireDepartmentClear(String departmentId, Object activePolicyId) {
    if (count("SELECT COUNT(*) FROM `user` WHERE department_id=? AND status='ACTIVE'", departmentId)
            > 0
        || count(
                "SELECT COUNT(*) FROM application WHERE dept_id=? AND status='IN_REVIEW'",
                departmentId)
            > 0
        || count(
                "SELECT COUNT(*) FROM template_department td JOIN flow_template t ON t.id=td.template_id WHERE td.department_id=? AND t.enabled=1",
                departmentId)
            > 0) throw new AuthFailure(409, "DEPARTMENT_IN_USE", 0);
    if (activePolicyId != null)
      for (JsonNode d : policy(activePolicyId).path("departments"))
        if (departmentId.equals(d.path("departmentId").asText()))
          throw new AuthFailure(409, "DEPARTMENT_IN_USE", 0);
  }

  private JsonNode policy(Object id) {
    try {
      return mapper.readTree(
          jdbc.queryForObject(
              "SELECT definition FROM policy_version WHERE id=?", String.class, id));
    } catch (JsonProcessingException ex) {
      throw WorkflowInput.unavailable();
    }
  }

  private long count(String sql, Object... args) {
    Long value = jdbc.queryForObject(sql, Long.class, args);
    return value == null ? 0 : value;
  }

  private static AuthFailure busy() {
    return new AuthFailure(409, "USER_HAS_RESPONSIBILITIES", 0);
  }
}
