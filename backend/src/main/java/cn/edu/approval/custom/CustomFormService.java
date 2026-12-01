package cn.edu.approval.custom;

import cn.edu.approval.application.FixedBusinessValidator;
import cn.edu.approval.common.BusinessAccess;
import cn.edu.approval.identity.AuthFailure;
import cn.edu.approval.identity.AuthPrincipal;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** Integration boundary. Caller owns application/config/file locks and submission transaction. */
@Service
@Profile("db & !migrate")
public class CustomFormService {
  private final JdbcTemplate jdbc;
  private final BusinessAccess access;
  private final ObjectMapper mapper;
  private final CustomSchemaValidator validator;

  public CustomFormService(
      JdbcTemplate jdbc,
      BusinessAccess access,
      ObjectMapper mapper,
      CustomSchemaValidator validator) {
    this.jdbc = jdbc;
    this.access = access;
    this.mapper = mapper;
    this.validator = validator;
  }

  public record VersionDefinition(
      String id, String templateId, int schemaVersion, ObjectNode definition) {}

  /** Internal authorized-call boundary, not a public arbitrary-version read endpoint. */
  public VersionDefinition getVersion(String versionId) {
    identifier(versionId);
    var rows = jdbc.queryForList("SELECT * FROM template_version WHERE id=?", versionId);
    if (rows.isEmpty()) throw new AuthFailure(404, "NOT_FOUND", 0);
    var row = rows.get(0);
    int schemaVersion = ((Number) row.get("schema_version")).intValue();
    if (schemaVersion != 1) throw new AuthFailure(400, "UNSUPPORTED_TEMPLATE_SCHEMA", 0);
    try {
      ObjectNode definition =
          validator.validateDefinition(mapper.readTree(row.get("definition").toString()));
      return new VersionDefinition(
          versionId, row.get("template_id").toString(), schemaVersion, definition);
    } catch (JsonProcessingException ex) {
      throw new AuthFailure(503, "TEMPLATE_UNAVAILABLE", 0);
    }
  }

  public VersionDefinition requireCreatable(AuthPrincipal principal, String versionId) {
    Map<String, Object> user = access.requireActive(principal);
    VersionDefinition version = getVersion(versionId);
    Long count =
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM flow_template t JOIN template_department td ON td.template_id=t.id JOIN department d ON d.id=td.department_id WHERE t.id=? AND t.enabled=1 AND d.enabled=1 AND td.department_id=?",
            Long.class,
            version.templateId(),
            user.get("department_id"));
    if (count == null || count == 0) throw new AuthFailure(400, "TEMPLATE_NOT_APPLICABLE", 0);
    return version;
  }

  public ObjectNode validateDraft(String versionId, JsonNode payload) {
    checkPayloadVersion(versionId, payload);
    VersionDefinition version = getVersion(versionId);
    ObjectNode values = validator.validateValues(version.definition(), payload, false, Map.of());
    ObjectNode result = mapper.createObjectNode();
    result.set("formValues", values);
    return result;
  }

  public void validateAttachmentField(String versionId, String fieldKey) {
    VersionDefinition version = getVersion(versionId);
    for (JsonNode field : version.definition().path("fields"))
      if (field.path("key").asText().equals(fieldKey)
          && field.path("type").asText().equals("ATTACHMENT")) return;
    CustomSchemaValidator.fail("fieldKey", "Unknown attachment field");
  }

  public ObjectNode validateSubmit(
      AuthPrincipal principal,
      String versionId,
      String title,
      String remark,
      JsonNode payload,
      List<FixedBusinessValidator.Binding> bindings) {
    VersionDefinition version = requireCreatable(principal, versionId);
    checkPayloadVersion(versionId, payload);
    CustomSchemaValidator.text(mapper.valueToTree(title), 200, true, "title");
    CustomSchemaValidator.text(mapper.valueToTree(remark), 2000, false, "remark");
    for (JsonNode node : version.definition().path("nodes"))
      if ("USER".equals(node.path("kind").asText())
          && principal.userId().equals(node.path("userId").asText()))
        throw new AuthFailure(400, "SELF_APPROVAL_FORBIDDEN", 0);
    Map<String, Integer> counts = new HashMap<>();
    for (FixedBusinessValidator.Binding binding : bindings) {
      if (!"READY".equals(binding.status())
          || !principal.userId().equals(binding.ownerId())
          || !"OK".equals(binding.integrityStatus()))
        CustomSchemaValidator.fail("bindings", "Unavailable attachment");
      if ("CUSTOM_FIELD".equals(binding.purpose())) {
        validateAttachmentField(versionId, binding.fieldKey());
        if (binding.draftTargetKey() != null
            || binding.expenseItemId() != null
            || binding.quoteId() != null)
          CustomSchemaValidator.fail("bindings", "Invalid attachment target");
        counts.merge(binding.fieldKey(), 1, Integer::sum);
      } else if (!"GENERAL".equals(binding.purpose())
          || binding.fieldKey() != null
          || binding.draftTargetKey() != null
          || binding.expenseItemId() != null
          || binding.quoteId() != null)
        CustomSchemaValidator.fail("bindings", "Invalid custom attachment purpose");
    }
    ObjectNode values = validator.validateValues(version.definition(), payload, true, counts);
    ObjectNode snapshot = mapper.createObjectNode();
    snapshot.put("schemaVersion", 1);
    snapshot.put("type", "CUSTOM");
    snapshot.put("templateVersionId", versionId);
    snapshot.put("title", title);
    snapshot.put("remark", remark);
    snapshot.putObject("payload").set("formValues", values);
    snapshot.set("definition", version.definition());
    return snapshot;
  }

  private static void checkPayloadVersion(String versionId, JsonNode payload) {
    if (payload != null
        && payload.has("templateVersionId")
        && (!payload.get("templateVersionId").isTextual()
            || !versionId.equals(payload.get("templateVersionId").asText())))
      CustomSchemaValidator.fail(
          "payload.templateVersionId", "Template version cannot change on an existing draft");
  }

  static void identifier(String value) {
    if (value == null) CustomSchemaValidator.fail("id", "Identifier required");
    CustomSchemaValidator.id(com.fasterxml.jackson.databind.node.TextNode.valueOf(value), "id");
  }
}
