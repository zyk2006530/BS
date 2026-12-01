package cn.edu.approval.workflow;

import static cn.edu.approval.workflow.WorkflowInput.conflict;
import static cn.edu.approval.workflow.WorkflowInput.fields;
import static cn.edu.approval.workflow.WorkflowInput.id;
import static cn.edu.approval.workflow.WorkflowInput.missing;
import static cn.edu.approval.workflow.WorkflowInput.opinion;
import static cn.edu.approval.workflow.WorkflowInput.string;
import static cn.edu.approval.workflow.WorkflowInput.text;
import static cn.edu.approval.workflow.WorkflowInput.unavailable;
import static cn.edu.approval.workflow.WorkflowInput.utc;
import static cn.edu.approval.workflow.WorkflowInput.version;

import cn.edu.approval.common.BusinessAccess;
import cn.edu.approval.identity.AuthPrincipal;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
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
public class WorkflowPolicyService {
  private final JdbcTemplate jdbc;
  private final BusinessAccess access;
  private final WorkflowRoutes routes;
  private final WorkflowBodies bodies;
  private final ObjectMapper mapper;
  private final Clock clock;
  private final TransactionTemplate tx;

  public WorkflowPolicyService(
      JdbcTemplate jdbc,
      BusinessAccess access,
      WorkflowRoutes routes,
      WorkflowBodies bodies,
      ObjectMapper mapper,
      Clock clock,
      PlatformTransactionManager manager) {
    this.jdbc = jdbc;
    this.access = access;
    this.routes = routes;
    this.bodies = bodies;
    this.mapper = mapper;
    this.clock = clock;
    tx = new TransactionTemplate(manager);
    tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
  }

  public Map<String, Object> list(AuthPrincipal actor) {
    return safe(
        () ->
            tx.execute(
                s -> {
                  access.requireAdmin(actor);
                  var config = jdbc.queryForMap("SELECT * FROM system_config WHERE id=1");
                  var result = new LinkedHashMap<String, Object>();
                  result.put("configVersion", string(config, "row_version"));
                  result.put("activePolicyVersionId", string(config, "active_policy_id"));
                  result.put(
                      "items",
                      jdbc.queryForList("SELECT * FROM policy_version ORDER BY id DESC").stream()
                          .map(this::summary)
                          .toList());
                  return result;
                }));
  }

  public Map<String, Object> create(AuthPrincipal actor, JsonNode body) {
    fields(body, Set.of("expectedConfigVersion", "reason", "definition"));
    String expected = id(text(body, "expectedConfigVersion"));
    String reason = opinion(body, "reason", true);
    JsonNode definition = body.path("definition");
    return safe(
        () ->
            tx.execute(
                s -> {
                  var config = lock(actor);
                  version(config, "row_version", expected);
                  routes.validatePolicy(definition);
                  String target =
                      bodies.insert(
                          "INSERT INTO policy_version(definition,created_by,created_at) VALUES (CAST(? AS JSON),?,?)",
                          definition.toString(),
                          actor.userId(),
                          now());
                  advance(actor, target, "CREATE_POLICY", reason, expected);
                  return Map.of(
                      "id", target, "configVersion", increment(expected), "definition", definition);
                }));
  }

  public Map<String, Object> publish(AuthPrincipal actor, String target, JsonNode body) {
    String policy = id(target);
    fields(body, Set.of("expectedConfigVersion", "reason"));
    String expected = id(text(body, "expectedConfigVersion"));
    String reason = opinion(body, "reason", true);
    return safe(
        () ->
            tx.execute(
                s -> {
                  var config = lock(actor);
                  version(config, "row_version", expected);
                  var rows = jdbc.queryForList("SELECT * FROM policy_version WHERE id=?", policy);
                  if (rows.size() != 1) throw missing();
                  var row = rows.get(0);
                  if (row.get("published_at") != null) throw conflict();
                  JsonNode definition = parse(string(row, "definition"));
                  routes.validatePolicy(definition);
                  jdbc.update(
                      "UPDATE policy_version SET published_at=?,published_by=? WHERE id=? AND published_at IS NULL",
                      now(),
                      actor.userId(),
                      policy);
                  jdbc.update("UPDATE system_config SET active_policy_id=? WHERE id=1", policy);
                  advance(actor, policy, "PUBLISH_POLICY", reason, expected);
                  return Map.of(
                      "id",
                      policy,
                      "policyVersionId",
                      policy,
                      "configVersion",
                      increment(expected),
                      "definition",
                      definition);
                }));
  }

  private Map<String, Object> lock(AuthPrincipal actor) {
    access.requireAdmin(actor);
    var config = jdbc.queryForMap("SELECT * FROM system_config WHERE id=1 FOR UPDATE");
    access.requireAdmin(actor);
    return config;
  }

  private void advance(
      AuthPrincipal actor, String target, String action, String reason, String version) {
    jdbc.update(
        "UPDATE system_config SET row_version=row_version+1,updated_at=? WHERE id=1", now());
    jdbc.update(
        "INSERT INTO audit_record(actor_id,target_type,target_id,action,before_values,after_values,reason,created_at) VALUES (?,'POLICY_VERSION',?,?,CAST(? AS JSON),CAST(? AS JSON),?,?)",
        actor.userId(),
        target,
        action,
        mapper.createObjectNode().put("configVersion", version).toString(),
        mapper
            .createObjectNode()
            .put("configVersion", increment(version))
            .put("policyVersionId", target)
            .toString(),
        reason,
        now());
  }

  private Map<String, Object> summary(Map<String, Object> row) {
    var result = new LinkedHashMap<String, Object>();
    result.put("id", string(row, "id"));
    result.put("definition", parse(string(row, "definition")));
    result.put("publishedAt", utc(row.get("published_at")));
    result.put("createdAt", utc(row.get("created_at")));
    return result;
  }

  private JsonNode parse(String json) {
    try {
      return mapper.readTree(json);
    } catch (JsonProcessingException ex) {
      throw unavailable();
    }
  }

  private LocalDateTime now() {
    return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
  }

  private static String increment(String value) {
    return new java.math.BigInteger(value).add(java.math.BigInteger.ONE).toString();
  }

  private static <T> T safe(Supplier<T> work) {
    try {
      return work.get();
    } catch (DataAccessException | TransactionException ex) {
      throw unavailable();
    }
  }
}
