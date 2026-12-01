package cn.edu.approval.workflow;

import static cn.edu.approval.workflow.WorkflowInput.MAX;
import static cn.edu.approval.workflow.WorkflowInput.conflict;
import static cn.edu.approval.workflow.WorkflowInput.fields;
import static cn.edu.approval.workflow.WorkflowInput.forbidden;
import static cn.edu.approval.workflow.WorkflowInput.id;
import static cn.edu.approval.workflow.WorkflowInput.invalid;
import static cn.edu.approval.workflow.WorkflowInput.key;
import static cn.edu.approval.workflow.WorkflowInput.missing;
import static cn.edu.approval.workflow.WorkflowInput.opinion;
import static cn.edu.approval.workflow.WorkflowInput.string;
import static cn.edu.approval.workflow.WorkflowInput.text;
import static cn.edu.approval.workflow.WorkflowInput.unavailable;
import static cn.edu.approval.workflow.WorkflowInput.utc;
import static cn.edu.approval.workflow.WorkflowInput.version;

import cn.edu.approval.application.FixedBusinessValidator;
import cn.edu.approval.common.BusinessAccess;
import cn.edu.approval.custom.CustomFormService;
import cn.edu.approval.identity.AuthPrincipal;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigInteger;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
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
public class WorkflowService {
  private final JdbcTemplate jdbc;
  private final BusinessAccess access;
  private final ObjectMapper mapper;
  private final Clock clock;
  private final FixedBusinessValidator validator;
  private final CustomFormService custom;
  private final WorkflowRoutes routes;
  private final WorkflowBodies bodies;
  private final TransactionTemplate tx;

  public WorkflowService(
      JdbcTemplate jdbc,
      BusinessAccess access,
      ObjectMapper mapper,
      Clock clock,
      FixedBusinessValidator validator,
      CustomFormService custom,
      WorkflowRoutes routes,
      WorkflowBodies bodies,
      PlatformTransactionManager manager) {
    this.jdbc = jdbc;
    this.access = access;
    this.mapper = mapper;
    this.clock = clock;
    this.validator = validator;
    this.custom = custom;
    this.routes = routes;
    this.bodies = bodies;
    tx = new TransactionTemplate(manager);
    // Keep business actions application -> inbox. Do not X-lock actor users here: two
    // opposite notifications would also acquire FK user locks and could create a user lock cycle.
    // READ_COMMITTED requireActive after the application lock reads current committed identity;
    // revocation after that check does not retroactively cancel an authorized in-flight action.
    tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
  }

  public Map<String, Object> preview(AuthPrincipal actor, String target, JsonNode body) {
    String appId = id(target);
    fields(body, Set.of("expectedVersion"));
    String expected = id(text(body, "expectedVersion"));
    return safe(
        () ->
            tx.execute(
                s -> {
                  var user = access.requireActive(actor);
                  var app = app(appId, false);
                  own(actor, app);
                  version(app, "row_version", expected);
                  if (!"DRAFT".equals(app.get("status"))) throw conflict();
                  var config = config(false);
                  var policy = policy(config);
                  var form = validate(actor, app, false);
                  String department = String.valueOf(user.get("department_id"));
                  var nodes =
                      routes.resolve(
                          policy,
                          actor.userId(),
                          department,
                          string(app, "type"),
                          form.path("amount").asText(null),
                          form.path("definition"));
                  var fresh = app(appId, false);
                  version(fresh, "row_version", expected);
                  if (!"DRAFT".equals(fresh.get("status"))) throw conflict();
                  return Map.of(
                      "id",
                      appId,
                      "rowVersion",
                      expected,
                      "configVersion",
                      config.get("row_version").toString(),
                      "policyVersionId",
                      config.get("active_policy_id").toString(),
                      "nodes",
                      nodes.stream().map(this::routeMap).toList(),
                      "formSnapshot",
                      form);
                }));
  }

  public Map<String, Object> submit(
      AuthPrincipal actor, String target, String requestKey, JsonNode body) {
    String appId = id(target);
    fields(body, Set.of("expectedVersion"));
    String expected = id(text(body, "expectedVersion"));
    String key = key(requestKey);
    byte[] hash = hash("SUBMIT", "/api/v1/applications/" + appId + "/submit", body);
    return safe(
        () ->
            tx.execute(
                s -> {
                  access.requireActive(actor);
                  var config = config(true);
                  var app = app(appId, true);
                  var user = access.requireActive(actor);
                  own(actor, app);
                  var replay = replay(actor, "SUBMIT", key, hash);
                  if (replay != null) return replay;
                  version(app, "row_version", expected);
                  if (!"DRAFT".equals(app.get("status"))) throw conflict();
                  String department = String.valueOf(user.get("department_id"));
                  var deps =
                      jdbc.queryForList(
                          "SELECT * FROM department WHERE id=? AND enabled=1", department);
                  if (deps.isEmpty()) throw conflict();
                  JsonNode policy = policy(config);
                  ObjectNode form = validate(actor, app, true);
                  checkLimits(appId, policy);
                  var route =
                      routes.resolve(
                          policy,
                          actor.userId(),
                          department,
                          string(app, "type"),
                          form.path("amount").asText(null),
                          form.path("definition"));
                  form.set(
                      "resolvedRoute",
                      mapper.valueToTree(route.stream().map(this::routeMap).toList()));
                  if (!"CUSTOM".equals(app.get("type")))
                    form.putObject("routeCondition")
                        .put("amountBasis", form.path("amount").textValue())
                        .put(
                            "enterpriseRequired",
                            route.stream().anyMatch(n -> n.kind().equals("ENTERPRISE_HEAD")));
                  Map<String, String> formalIds =
                      bodies.persist(
                          appId, string(app, "type"), string(app, "template_version_id"), form);
                  form.set("formalRowIds", mapper.valueToTree(formalIds));
                  String instance =
                      bodies.insert(
                          "INSERT INTO flow_instance(application_id,policy_version_id,policy_snapshot,form_snapshot,timeout_hours,created_at) VALUES (?,?,CAST(? AS JSON),CAST(? AS JSON),?,?)",
                          appId,
                          config.get("active_policy_id"),
                          policy.toString(),
                          form.toString(),
                          policy.path("timeoutHours").intValue(),
                          now());
                  int index = 0;
                  for (var node : route) {
                    boolean current = index == 0;
                    bodies.insert(
                        "INSERT INTO instance_node(instance_id,order_no,node_key,name,kind,approver_id,original_approver_id,approver_snapshot,status,assignment_version,activated_at,due_at) VALUES (?,?,?,?,?,?,?,CAST(? AS JSON),?,1,?,?)",
                        instance,
                        ++index,
                        node.key(),
                        node.name(),
                        node.kind(),
                        node.approverId(),
                        node.approverId(),
                        node.snapshot().toString(),
                        current ? "PENDING" : "WAITING",
                        current ? now() : null,
                        current ? now().plusHours(policy.path("timeoutHours").intValue()) : null);
                  }
                  String number = number(string(app, "type"), appId, clock);
                  jdbc.update(
                      "UPDATE application SET application_no=?,dept_id=?,applicant_name_snapshot=?,applicant_department_name_snapshot=?,status='IN_REVIEW',amount=?,submitted_at=?,updated_at=?,row_version=row_version+1 WHERE id=?",
                      number,
                      department,
                      user.get("name"),
                      deps.get(0).get("name"),
                      form.path("amount").asText(null),
                      now(),
                      now(),
                      appId);
                  jdbc.update("DELETE FROM application_draft WHERE application_id=?", appId);
                  record(
                      actor, appId, null, "SUBMIT", "", increment(expected), null, key, null, null);
                  notify(appId, increment(expected), Map.of(route.get(0).approverId(), "NEW_TASK"));
                  var result = detailData(actor, app(appId, false));
                  remember(actor, "SUBMIT", key, hash, appId, result);
                  return result;
                }));
  }

  public Map<String, Object> act(
      AuthPrincipal actor, String target, String action, String requestKey, JsonNode body) {
    boolean withdrawal = action.equals("WITHDRAW");
    if (!Set.of("WITHDRAW", "APPROVE", "REJECT").contains(action)) throw invalid();
    String targetId = id(target);
    fields(body, Set.of("expectedVersion", "opinion"));
    String expected = id(text(body, "expectedVersion"));
    String opinion = opinion(body, "opinion", action.equals("REJECT"));
    String key = key(requestKey);
    String path =
        withdrawal
            ? "/api/v1/applications/" + targetId + "/withdraw"
            : "/api/v1/tasks/" + targetId + "/" + action.toLowerCase(java.util.Locale.ROOT);
    byte[] hash = hash(action, path, body);
    return safe(
        () ->
            tx.execute(
                s -> {
                  access.requireActive(actor);
                  String appId = withdrawal ? targetId : nodeApplication(targetId);
                  var app = app(appId, true);
                  access.requireActive(actor);
                  if (app == null || !access.canRead(actor, app)) throw missing();
                  var replay = replay(actor, action, key, hash);
                  if (replay != null) return replay;
                  version(app, "row_version", expected);
                  if (!"IN_REVIEW".equals(app.get("status"))) throw conflict();
                  Map<String, Object> node = null;
                  Map<String, String> events = new LinkedHashMap<>();
                  String nextStatus = "IN_REVIEW";
                  if (withdrawal) {
                    if (!actor.userId().equals(string(app, "applicant_id"))) throw forbidden();
                    for (var current :
                        jdbc.queryForList(
                            "SELECT * FROM instance_node WHERE instance_id=(SELECT id FROM flow_instance WHERE application_id=?) AND status='PENDING'",
                            appId))
                      events.put(current.get("approver_id").toString(), "TASK_CANCELLED");
                    jdbc.update(
                        "UPDATE instance_node SET status='CANCELLED' WHERE instance_id=(SELECT id FROM flow_instance WHERE application_id=?) AND status IN ('WAITING','PENDING')",
                        appId);
                    nextStatus = "WITHDRAWN";
                  } else {
                    node = node(targetId);
                    if (!actor.userId().equals(string(node, "approver_id"))
                        || actor.userId().equals(string(app, "applicant_id"))) throw forbidden();
                    if (!"PENDING".equals(node.get("status"))) throw conflict();
                    jdbc.update(
                        "UPDATE instance_node SET status=?,handled_at=? WHERE id=?",
                        action.equals("APPROVE") ? "APPROVED" : "REJECTED",
                        now(),
                        targetId);
                    if (action.equals("REJECT")) {
                      nextStatus = "REJECTED";
                      jdbc.update(
                          "UPDATE instance_node SET status='CANCELLED' WHERE instance_id=? AND status='WAITING'",
                          node.get("instance_id"));
                    } else {
                      var waiting =
                          jdbc.queryForList(
                              "SELECT n.*,f.timeout_hours FROM instance_node n JOIN flow_instance f ON f.id=n.instance_id WHERE n.instance_id=? AND n.status='WAITING' ORDER BY n.order_no LIMIT 1",
                              node.get("instance_id"));
                      if (waiting.isEmpty()) nextStatus = "APPROVED";
                      else {
                        var next = waiting.get(0);
                        jdbc.update(
                            "UPDATE instance_node SET status='PENDING',activated_at=?,due_at=? WHERE id=?",
                            now(),
                            now().plusHours(((Number) next.get("timeout_hours")).longValue()),
                            next.get("id"));
                        events.put(next.get("approver_id").toString(), "NEW_TASK");
                      }
                    }
                  }
                  jdbc.update(
                      "UPDATE application SET status=?,row_version=row_version+1,updated_at=? WHERE id=?",
                      nextStatus,
                      now(),
                      appId);
                  record(
                      actor,
                      appId,
                      node == null ? null : targetId,
                      action,
                      opinion,
                      increment(expected),
                      node == null ? null : string(node, "assignment_version"),
                      key,
                      null,
                      null);
                  events.put(
                      string(app, "applicant_id"),
                      withdrawal ? "WITHDRAWN" : action.equals("REJECT") ? "REJECTED" : "APPROVED");
                  notify(appId, increment(expected), events);
                  var result = detailData(actor, app(appId, false));
                  remember(actor, action, key, hash, appId, result);
                  return result;
                }));
  }

  public Map<String, Object> reassign(
      AuthPrincipal actor, String target, String requestKey, JsonNode body) {
    String nodeId = id(target);
    fields(body, Set.of("expectedConfigVersion", "expectedVersion", "newApproverId", "reason"));
    String expected = id(text(body, "expectedVersion")),
        configuration = id(text(body, "expectedConfigVersion")),
        replacement = id(text(body, "newApproverId"));
    String reason = opinion(body, "reason", true), key = key(requestKey);
    byte[] hash = hash("REASSIGN", "/api/v1/admin/tasks/" + nodeId + "/reassign", body);
    return safe(
        () ->
            tx.execute(
                s -> {
                  var config = config(true);
                  access.requireAdmin(actor);
                  var replay = replay(actor, "REASSIGN", key, hash);
                  if (replay != null) return replay;
                  version(config, "row_version", configuration);
                  String appId = nodeApplication(nodeId);
                  var initial = node(nodeId);
                  var users = new java.util.TreeSet<String>(Comparator.comparing(BigInteger::new));
                  users.add(replacement);
                  users.add(string(initial, "approver_id"));
                  for (String user : users)
                    jdbc.queryForList("SELECT id FROM `user` WHERE id=? FOR UPDATE", user);
                  var app = app(appId, true);
                  access.requireAdmin(actor);
                  var node = node(nodeId);
                  version(app, "row_version", expected);
                  if (!"IN_REVIEW".equals(app.get("status"))
                      || !Set.of("WAITING", "PENDING").contains(node.get("status")))
                    throw conflict();
                  if (replacement.equals(string(app, "applicant_id"))
                      || replacement.equals(string(node, "approver_id"))) throw conflict();
                  if (MAX.equals(new BigInteger(string(node, "assignment_version"))))
                    throw conflict();
                  String kind = string(node, "kind");
                  routes.person(
                      replacement, kind, kind.equals("DEPT_HEAD") ? string(app, "dept_id") : null);
                  int hours =
                      jdbc.queryForObject(
                          "SELECT timeout_hours FROM flow_instance WHERE application_id=?",
                          Integer.class,
                          appId);
                  boolean pending = "PENDING".equals(node.get("status"));
                  jdbc.update(
                      "UPDATE instance_node SET approver_id=?,assignment_version=assignment_version+1,activated_at=?,due_at=? WHERE id=?",
                      replacement,
                      pending ? now() : null,
                      pending ? now().plusHours(hours) : null,
                      nodeId);
                  jdbc.update(
                      "UPDATE application SET row_version=row_version+1,updated_at=? WHERE id=?",
                      now(),
                      appId);
                  jdbc.update(
                      "UPDATE system_config SET row_version=row_version+1,updated_at=? WHERE id=1",
                      now());
                  record(
                      actor,
                      appId,
                      nodeId,
                      "REASSIGN",
                      reason,
                      increment(expected),
                      increment(string(node, "assignment_version")),
                      key,
                      Map.of("approverId", string(node, "approver_id")),
                      Map.of("approverId", replacement));
                  audit(
                      actor,
                      "INSTANCE_NODE",
                      nodeId,
                      "REASSIGN",
                      reason,
                      Map.of("approverId", string(node, "approver_id")),
                      Map.of("approverId", replacement));
                  if (pending)
                    notify(
                        appId,
                        increment(expected),
                        Map.of(
                            replacement,
                            "NEW_TASK",
                            string(node, "approver_id"),
                            "TASK_REASSIGNED"));
                  var result = new LinkedHashMap<String, Object>();
                  result.put("id", appId);
                  result.put("rowVersion", increment(expected));
                  result.put("status", app.get("status"));
                  result.put("configVersion", increment(configuration));
                  result.put("node", nodeMap(node(nodeId)));
                  remember(actor, "REASSIGN", key, hash, appId, result);
                  return result;
                }));
  }

  public Map<String, Object> detail(AuthPrincipal actor, String target) {
    String appId = id(target);
    return safe(
        () ->
            tx.execute(
                s -> {
                  access.requireActive(actor);
                  var row = app(appId, false);
                  if (row == null || !access.canRead(actor, row)) throw missing();
                  return detailData(actor, row);
                }));
  }

  public ObjectNode formSnapshot(String applicationId) {
    var values =
        jdbc.queryForList(
            "SELECT form_snapshot FROM flow_instance WHERE application_id=?",
            String.class,
            id(applicationId));
    if (values.size() != 1) throw unavailable();
    return (ObjectNode) parse(values.get(0));
  }

  private Map<String, Object> detailData(AuthPrincipal actor, Map<String, Object> app) {
    Map<String, Object> out = new LinkedHashMap<>();
    String appId = string(app, "id");
    out.put("id", appId);
    out.put("rowVersion", string(app, "row_version"));
    out.put("status", app.get("status"));
    out.put("applicationNo", app.get("application_no"));
    out.put(
        "amount",
        app.get("amount") == null
            ? null
            : new java.math.BigDecimal(app.get("amount").toString()).setScale(2).toPlainString());
    out.put("formSnapshot", formSnapshot(appId));
    List<Map<String, Object>> nodes =
        jdbc
            .queryForList(
                "SELECT n.* FROM instance_node n JOIN flow_instance f ON f.id=n.instance_id WHERE f.application_id=? ORDER BY n.order_no",
                appId)
            .stream()
            .map(this::nodeMap)
            .toList();
    out.put("nodes", nodes);
    out.put(
        "currentNode",
        nodes.stream().filter(n -> "PENDING".equals(n.get("status"))).findFirst().orElse(null));
    out.put(
        "history",
        jdbc
            .queryForList(
                "SELECT CAST(id AS CHAR) id,CAST(node_id AS CHAR) nodeId,CAST(actor_id AS CHAR) actorId,action,opinion,CAST(application_version AS CHAR) applicationVersion,CAST(assignment_version AS CHAR) assignmentVersion,actor_snapshot AS actorSnapshot,before_values AS beforeValues,after_values AS afterValues,created_at AS createdAt FROM approval_record WHERE application_id=? ORDER BY id",
                appId)
            .stream()
            .map(this::historyMap)
            .toList());
    List<String> actions = new ArrayList<>();
    if ("IN_REVIEW".equals(app.get("status"))) {
      if (actor.userId().equals(string(app, "applicant_id"))) actions.add("WITHDRAW");
      else if (nodes.stream()
          .anyMatch(
              n -> actor.userId().equals(n.get("approverId")) && "PENDING".equals(n.get("status"))))
        actions.addAll(List.of("APPROVE", "REJECT"));
    }
    out.put("allowedActions", actions);
    return out;
  }

  private Map<String, Object> historyMap(Map<String, Object> row) {
    var out = new LinkedHashMap<>(row);
    out.put("createdAt", utc(row.get("createdAt")));
    for (String k : List.of("actorSnapshot", "beforeValues", "afterValues"))
      if (row.get(k) != null) out.put(k, parse(row.get(k).toString()));
    return out;
  }

  private Map<String, Object> nodeMap(Map<String, Object> n) {
    var out = new LinkedHashMap<String, Object>();
    for (String k : List.of("id", "name", "kind", "status")) out.put(k, string(n, k));
    out.put("orderNo", n.get("order_no"));
    out.put("approverId", string(n, "approver_id"));
    out.put("originalApproverId", string(n, "original_approver_id"));
    out.put("assignmentVersion", string(n, "assignment_version"));
    out.put("approverSnapshot", parse(string(n, "approver_snapshot")));
    out.put("activatedAt", utc(n.get("activated_at")));
    out.put("dueAt", utc(n.get("due_at")));
    return out;
  }

  private Map<String, Object> routeMap(WorkflowRoutes.Node n) {
    return Map.of(
        "key",
        n.key(),
        "name",
        n.name(),
        "kind",
        n.kind(),
        "approverId",
        n.approverId(),
        "approverSnapshot",
        n.snapshot());
  }

  private ObjectNode validate(AuthPrincipal actor, Map<String, Object> app, boolean lockFiles) {
    String appId = string(app, "id");
    if (lockFiles)
      for (var f :
          jdbc.queryForList(
              "SELECT file_id FROM file_binding WHERE application_id=? ORDER BY file_id", appId))
        jdbc.queryForList("SELECT id FROM file_object WHERE id=? FOR UPDATE", f.get("file_id"));
    var drafts = jdbc.queryForList("SELECT * FROM application_draft WHERE application_id=?", appId);
    if (drafts.size() != 1 || !"1".equals(string(drafts.get(0), "draft_schema_version")))
      throw unavailable();
    JsonNode payload = parse(string(drafts.get(0), "payload"));
    var bindings = bindings(appId);
    if ("CUSTOM".equals(app.get("type"))) {
      String version = string(app, "template_version_id");
      custom.requireCreatable(actor, version);
      return custom.validateSubmit(
          actor, version, string(app, "title"), string(app, "remark"), payload, bindings);
    }
    return validator
        .validate(
            actor.userId(),
            string(app, "type"),
            string(app, "title"),
            string(app, "remark"),
            payload,
            bindings)
        .formSnapshot();
  }

  private List<FixedBusinessValidator.Binding> bindings(String appId) {
    return jdbc
        .queryForList(
            "SELECT b.*,f.owner_id,f.status,f.integrity_status,f.verified_at,f.original_name,f.media_type,f.byte_size,HEX(f.sha256) file_digest,HEX(b.receipt_sha256) receipt_digest FROM file_binding b JOIN file_object f ON f.id=b.file_id WHERE b.application_id=? ORDER BY b.id",
            appId)
        .stream()
        .map(
            r ->
                new FixedBusinessValidator.Binding(
                    string(r, "id"),
                    string(r, "file_id"),
                    string(r, "purpose"),
                    string(r, "draft_target_key"),
                    string(r, "receipt_number"),
                    string(r, "original_name"),
                    string(r, "media_type"),
                    string(r, "byte_size"),
                    string(r, "file_digest"),
                    string(r, "status"),
                    string(r, "owner_id"),
                    string(r, "expense_item_id"),
                    string(r, "quote_id"),
                    string(r, "field_key"),
                    string(r, "receipt_digest"),
                    utc(r.get("created_at")),
                    string(r, "integrity_status"),
                    utc(r.get("verified_at"))))
        .toList();
  }

  private void checkLimits(String app, JsonNode policy) {
    var files =
        jdbc.queryForList(
            "SELECT f.byte_size FROM file_binding b JOIN file_object f ON f.id=b.file_id WHERE b.application_id=?",
            app);
    if (files.size() > policy.path("maxFiles").intValue()) throw invalid();
    long total = 0;
    for (var f : files) {
      long size = ((Number) f.get("byte_size")).longValue();
      if (size > Long.parseLong(text(policy, "maxFileBytes"))) throw invalid();
      total += size;
    }
    if (total > Long.parseLong(text(policy, "maxTotalBytes"))) throw invalid();
  }

  private void notify(String app, String version, Map<String, String> events) {
    var users = events.keySet().stream().sorted(Comparator.comparing(BigInteger::new)).toList();
    for (String user : users) {
      var rows = jdbc.queryForList("SELECT * FROM inbox_state WHERE user_id=? FOR UPDATE", user);
      if (rows.size() != 1) throw unavailable();
      var box = rows.get(0);
      if (MAX.equals(new BigInteger(string(box, "last_delivery_seq")))
          || MAX.equals(new BigInteger(string(box, "revision")))) throw conflict();
      String event = events.get(user), eventKey = app + ":" + version + ":" + event;
      Long existing =
          jdbc.queryForObject(
              "SELECT COUNT(*) FROM notification WHERE recipient_id=? AND event_key=?",
              Long.class,
              user,
              eventKey);
      if (existing != null && existing > 0) continue;
      jdbc.update(
          "UPDATE inbox_state SET last_delivery_seq=last_delivery_seq+1,revision=revision+1,updated_at=? WHERE user_id=?",
          now(),
          user);
      String notification =
          bodies.insert(
              "INSERT INTO notification(recipient_id,application_id,delivery_seq,event_key,type,summary,created_at) VALUES (?,?,?,?,?,?,?)",
              user,
              app,
              increment(string(box, "last_delivery_seq")),
              eventKey,
              event,
              "申请状态更新",
              now());
      jdbc.update(
          "INSERT INTO mail_delivery(notification_id,recipient_email_snapshot,status,attempts,next_retry_at,created_at,updated_at) SELECT ?,email,'PENDING',0,?,?,? FROM `user` WHERE id=?",
          notification,
          now(),
          now(),
          now(),
          user);
    }
  }

  private void record(
      AuthPrincipal actor,
      String app,
      String node,
      String action,
      String opinion,
      String version,
      String assignment,
      String key,
      Object before,
      Object after) {
    var user = access.requireActive(actor);
    jdbc.update(
        "INSERT INTO approval_record(application_id,node_id,actor_id,action,opinion,application_version,assignment_version,request_key,actor_snapshot,before_values,after_values,created_at) VALUES (?,?,?,?,?,?,?,?,CAST(? AS JSON),CAST(? AS JSON),CAST(? AS JSON),?)",
        app,
        node,
        actor.userId(),
        action,
        opinion,
        version,
        assignment,
        key,
        mapper
            .createObjectNode()
            .put("id", actor.userId())
            .put("name", user.get("name").toString())
            .toString(),
        before == null ? null : mapper.valueToTree(before).toString(),
        after == null ? null : mapper.valueToTree(after).toString(),
        now());
  }

  private void audit(
      AuthPrincipal actor,
      String type,
      String target,
      String action,
      String reason,
      Object before,
      Object after) {
    jdbc.update(
        "INSERT INTO audit_record(actor_id,target_type,target_id,action,before_values,after_values,reason,created_at) VALUES (?,?,?,?,CAST(? AS JSON),CAST(? AS JSON),?,?)",
        actor.userId(),
        type,
        target,
        action,
        mapper.valueToTree(before).toString(),
        mapper.valueToTree(after).toString(),
        reason,
        now());
  }

  private Map<String, Object> replay(AuthPrincipal actor, String action, String key, byte[] hash) {
    var rows =
        jdbc.queryForList(
            "SELECT payload_hash,result_summary FROM request_record WHERE actor_id=? AND action=? AND request_key=?",
            actor.userId(),
            action,
            key);
    if (rows.isEmpty()) return null;
    var row = rows.get(0);
    if (!MessageDigest.isEqual(hash, (byte[]) row.get("payload_hash"))) throw conflict();
    return mapper.convertValue(
        parse(string(row, "result_summary")),
        new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
  }

  private void remember(
      AuthPrincipal actor,
      String action,
      String key,
      byte[] hash,
      String app,
      Map<String, Object> result) {
    jdbc.update(
        "INSERT INTO request_record(actor_id,action,request_key,payload_hash,target_id,result_code,result_summary,created_at) VALUES (?,?,?,?,?,'SUCCESS',CAST(? AS JSON),?)",
        actor.userId(),
        action,
        key,
        hash,
        app,
        mapper.valueToTree(result).toString(),
        now());
  }

  private byte[] hash(String action, String path, JsonNode body) {
    try {
      return MessageDigest.getInstance("SHA-256")
          .digest(
              ("POST\n" + path + "\n" + action + "\n" + canonical(body))
                  .getBytes(java.nio.charset.StandardCharsets.UTF_8));
    } catch (java.security.NoSuchAlgorithmException ex) {
      throw new IllegalStateException("SHA-256 unavailable", ex);
    }
  }

  private JsonNode canonical(JsonNode body) {
    if (body.isObject()) {
      ObjectNode result = mapper.createObjectNode();
      Map<String, JsonNode> sorted = new java.util.TreeMap<>();
      body.properties().forEach(e -> sorted.put(e.getKey(), canonical(e.getValue())));
      sorted.forEach(result::set);
      return result;
    }
    if (body.isArray()) {
      var result = mapper.createArrayNode();
      body.forEach(n -> result.add(canonical(n)));
      return result;
    }
    return body;
  }

  private Map<String, Object> config(boolean lock) {
    var rows =
        jdbc.queryForList("SELECT * FROM system_config WHERE id=1" + (lock ? " FOR UPDATE" : ""));
    if (rows.size() != 1) throw unavailable();
    return rows.get(0);
  }

  private JsonNode policy(Map<String, Object> config) {
    if (config.get("active_policy_id") == null)
      throw new cn.edu.approval.identity.AuthFailure(409, "POLICY_NOT_PUBLISHED", 0);
    var rows =
        jdbc.queryForList(
            "SELECT definition FROM policy_version WHERE id=? AND published_at IS NOT NULL",
            String.class,
            config.get("active_policy_id"));
    if (rows.size() != 1) throw unavailable();
    return parse(rows.get(0));
  }

  private Map<String, Object> app(String target, boolean lock) {
    var rows =
        jdbc.queryForList(
            "SELECT * FROM application WHERE id=?" + (lock ? " FOR UPDATE" : ""), target);
    return rows.isEmpty() ? null : rows.get(0);
  }

  private Map<String, Object> node(String target) {
    var rows = jdbc.queryForList("SELECT * FROM instance_node WHERE id=?", target);
    if (rows.size() != 1) throw missing();
    return rows.get(0);
  }

  private String nodeApplication(String target) {
    var rows =
        jdbc.queryForList(
            "SELECT f.application_id FROM flow_instance f JOIN instance_node n ON n.instance_id=f.id WHERE n.id=?",
            String.class,
            target);
    if (rows.size() != 1) throw missing();
    return rows.get(0);
  }

  private static void own(AuthPrincipal actor, Map<String, Object> app) {
    if (app == null || !actor.userId().equals(string(app, "applicant_id"))) throw missing();
  }

  private JsonNode parse(String value) {
    try {
      return mapper.readTree(value);
    } catch (JsonProcessingException ex) {
      throw unavailable();
    }
  }

  private LocalDateTime now() {
    return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
  }

  private static String increment(String value) {
    return new BigInteger(value).add(BigInteger.ONE).toString();
  }

  private static <T> T safe(Supplier<T> work) {
    try {
      return work.get();
    } catch (org.springframework.dao.DuplicateKeyException ex) {
      throw conflict();
    } catch (DataAccessException | TransactionException ex) {
      throw unavailable();
    }
  }

  public static String number(String type, String id, Clock clock) {
    String prefix =
        switch (type) {
          case "PURCHASE" -> "CG";
          case "TRAVEL" -> "CL";
          case "REIMBURSEMENT" -> "BX";
          case "CUSTOM" -> "ZD";
          default -> throw invalid();
        };
    return prefix
        + "-"
        + clock
            .instant()
            .atZone(ZoneId.of("Asia/Shanghai"))
            .toLocalDate()
            .format(DateTimeFormatter.BASIC_ISO_DATE)
        + "-"
        + "0".repeat(20 - id.length())
        + id;
  }
}
