package cn.edu.approval.custom;

import cn.edu.approval.application.FixedBusinessFailure;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;

/** Bounded schema-v1 interpreter: no expressions, scripts, visibility or route conditions. */
@Component
public final class CustomSchemaValidator {
  private static final Set<String> TYPES =
      Set.of("SINGLE_LINE", "MULTI_LINE", "NUMBER", "DATE", "SELECT", "ATTACHMENT");
  private static final Set<String> RESERVED =
      Set.of(
          "applicantId",
          "departmentId",
          "status",
          "amount",
          "approverId",
          "submittedAt",
          "id",
          "templateVersionId",
          "userId",
          "role",
          "roles",
          "roleIds",
          "applicant_id",
          "department_id",
          "approver_id",
          "schemaVersion",
          "templateId",
          "type",
          "title",
          "remark",
          "rowVersion",
          "createdAt",
          "updatedAt",
          "flowInstanceId",
          "applicationId");

  public ObjectNode validateDefinition(JsonNode definition) {
    object(definition, "definition");
    keys(definition, Set.of("schemaVersion", "fields", "nodes", "rules"), "definition");
    if (!definition.path("schemaVersion").isIntegralNumber()
        || !definition.path("schemaVersion").canConvertToInt()
        || definition.path("schemaVersion").intValue() != 1)
      fail("definition.schemaVersion", "Unsupported schema version");
    JsonNode fields = definition.path("fields");
    if (!fields.isArray() || fields.isEmpty() || fields.size() > 100)
      fail("definition.fields", "Expected 1 to 100 fields");
    Map<String, JsonNode> indexed = new LinkedHashMap<>();
    for (JsonNode field : fields) {
      object(field, "definition.fields");
      keys(
          field,
          Set.of(
              "key",
              "label",
              "type",
              "required",
              "minLength",
              "maxLength",
              "min",
              "max",
              "precision",
              "minDate",
              "maxDate",
              "options",
              "minCount",
              "maxCount",
              "numericKind"),
          "definition.fields");
      String key = text(field.path("key"), 64, true, "definition.fields.key");
      if (!key.matches("[A-Za-z][A-Za-z0-9_]{0,63}")
          || RESERVED.contains(key)
          || indexed.putIfAbsent(key, field) != null)
        fail("definition.fields.key", "Invalid, reserved or duplicate key");
      text(field.path("label"), 80, true, "definition.fields.label");
      String type = field.path("type").asText();
      if (!TYPES.contains(type) || !field.path("required").isBoolean())
        fail("definition.fields", "Invalid field type or required flag");
      Set<String> constraints =
          switch (type) {
            case "SINGLE_LINE", "MULTI_LINE" -> Set.of("minLength", "maxLength");
            case "NUMBER" -> Set.of("min", "max", "precision", "numericKind");
            case "DATE" -> Set.of("minDate", "maxDate");
            case "SELECT" -> Set.of("options");
            default -> Set.of("minCount", "maxCount");
          };
      field
          .fieldNames()
          .forEachRemaining(
              name -> {
                if (!Set.of("key", "label", "type", "required").contains(name)
                    && !constraints.contains(name))
                  fail("definition.fields." + key, "Constraint does not match field type");
              });
      integerRange(field, "minLength", "maxLength", type.equals("SINGLE_LINE") ? 200 : 2000);
      integerRange(field, "minCount", "maxCount", 20);
      if (field.has("precision")
          && (!field.get("precision").isIntegralNumber()
              || !field.get("precision").canConvertToInt()
              || field.get("precision").intValue() < 0
              || field.get("precision").intValue() > 6))
        fail("definition.fields." + key, "Precision must be 0 to 6");
      if (field.has("numericKind")
          && !Set.of("NUMBER", "MONEY").contains(field.get("numericKind").asText()))
        fail("definition.fields." + key, "Invalid numeric kind");
      if ("MONEY".equals(field.path("numericKind").asText())
          && field.path("precision").asInt(2) > 2)
        fail("definition.fields." + key, "Money precision cannot exceed 2");
      if (field.has("min")) decimal(field.get("min"), "definition.fields.min", 6);
      if (field.has("max")) decimal(field.get("max"), "definition.fields.max", 6);
      if (field.has("min")
          && field.has("max")
          && decimal(field.get("min"), key, 6).compareTo(decimal(field.get("max"), key, 6)) > 0)
        fail(key, "Inverted range");
      if (field.has("minDate")) date(field.get("minDate"), key);
      if (field.has("maxDate")) date(field.get("maxDate"), key);
      if (field.has("minDate")
          && field.has("maxDate")
          && date(field.get("minDate"), key).isAfter(date(field.get("maxDate"), key)))
        fail(key, "Inverted date range");
      if (type.equals("SELECT")) {
        JsonNode options = field.path("options");
        if (!options.isArray() || options.isEmpty() || options.size() > 100)
          fail(key, "Expected 1 to 100 options");
        Set<String> seen = new HashSet<>();
        for (JsonNode option : options)
          if (!seen.add(text(option, 80, true, key))) fail(key, "Duplicate option");
      }
    }
    JsonNode nodes = definition.path("nodes");
    if (!nodes.isArray() || nodes.size() < 2 || nodes.size() > 20)
      fail("definition.nodes", "Expected 2 to 20 ordered nodes");
    Set<String> nodeKeys = new HashSet<>();
    for (JsonNode node : nodes) {
      object(node, "definition.nodes");
      keys(node, Set.of("key", "name", "kind", "userId"), "definition.nodes");
      String key = text(node.path("key"), 64, true, "definition.nodes.key");
      if (!key.matches("[A-Za-z][A-Za-z0-9_]{0,63}") || !nodeKeys.add(key))
        fail("definition.nodes.key", "Invalid or duplicate node key");
      text(node.path("name"), 80, true, "definition.nodes.name");
      String kind = node.path("kind").asText();
      if (!Set.of("USER", "DEPARTMENT_HEAD").contains(kind))
        fail("definition.nodes.kind", "Unsupported node kind");
      if (kind.equals("USER")) id(node.path("userId"), "definition.nodes.userId");
      else if (node.has("userId"))
        fail("definition.nodes.userId", "Department-head node cannot specify a user");
    }
    JsonNode rules = definition.path("rules");
    if (!rules.isArray() || rules.size() > 100)
      fail("definition.rules", "Expected bounded rules array");
    Set<String> targets = new HashSet<>();
    for (JsonNode rule : rules) {
      object(rule, "definition.rules");
      keys(rule, Set.of("fieldKey", "conditions"), "definition.rules");
      String target = rule.path("fieldKey").asText();
      if (!indexed.containsKey(target) || !targets.add(target))
        fail("definition.rules.fieldKey", "Unknown or duplicate target");
      JsonNode conditions = rule.path("conditions");
      if (!conditions.isArray() || conditions.isEmpty() || conditions.size() > 8)
        fail("definition.rules.conditions", "Expected 1 to 8 AND conditions");
      for (JsonNode condition : conditions) {
        object(condition, "definition.rules.conditions");
        keys(condition, Set.of("fieldKey", "operator", "value"), "definition.rules.conditions");
        String ref = condition.path("fieldKey").asText();
        JsonNode source = indexed.get(ref);
        if (source == null
            || ref.equals(target)
            || source.path("type").asText().equals("ATTACHMENT"))
          fail("definition.rules.conditions.fieldKey", "Expected another non-attachment field");
        String op = condition.path("operator").asText();
        boolean ordered = Set.of("NUMBER", "DATE").contains(source.path("type").asText());
        if (!(ordered ? Set.of("EQ", "NE", "GT", "GE", "LT", "LE") : Set.of("EQ", "NE"))
            .contains(op))
          fail("definition.rules.conditions.operator", "Operator does not match field type");
        validateValue(source, condition.path("value"), "definition.rules.conditions.value", false);
        if (empty(condition.path("value")))
          fail("definition.rules.conditions.value", "Comparison constant required");
      }
    }
    return ((ObjectNode) definition).deepCopy();
  }

  public ObjectNode validateValues(
      JsonNode definition,
      JsonNode payload,
      boolean complete,
      Map<String, Integer> attachmentCounts) {
    validateDefinition(definition);
    object(payload, "payload");
    keys(payload, Set.of("formValues", "templateVersionId"), "payload");
    JsonNode values = payload.path("formValues");
    object(values, "payload.formValues");
    Map<String, JsonNode> fields = new LinkedHashMap<>();
    definition.path("fields").forEach(field -> fields.put(field.path("key").asText(), field));
    values
        .fieldNames()
        .forEachRemaining(
            key -> {
              if (!fields.containsKey(key)
                  || fields.get(key).path("type").asText().equals("ATTACHMENT"))
                fail("payload.formValues." + key, "Unknown or attachment-only field");
            });
    for (var entry : fields.entrySet()) {
      String key = entry.getKey();
      JsonNode field = entry.getValue();
      if (!field.path("type").asText().equals("ATTACHMENT"))
        validateValue(field, values.path(key), "payload.formValues." + key, true);
    }
    if (complete) {
      Set<String> required = new HashSet<>();
      fields.forEach(
          (key, field) -> {
            if (field.path("required").asBoolean()) required.add(key);
          });
      for (JsonNode rule : definition.path("rules")) {
        boolean matches = true;
        for (JsonNode condition : rule.path("conditions")) {
          String ref = condition.path("fieldKey").asText();
          JsonNode value = values.path(ref);
          if (empty(value)) {
            matches = false;
            break;
          }
          JsonNode source = fields.get(ref);
          int comparison = compare(source, value, condition.path("value"));
          boolean match =
              switch (condition.path("operator").asText()) {
                case "EQ" -> comparison == 0;
                case "NE" -> comparison != 0;
                case "GT" -> comparison > 0;
                case "GE" -> comparison >= 0;
                case "LT" -> comparison < 0;
                default -> comparison <= 0;
              };
          if (!match) {
            matches = false;
            break;
          }
        }
        if (matches) required.add(rule.path("fieldKey").asText());
      }
      fields.forEach(
          (key, field) -> {
            if (field.path("type").asText().equals("ATTACHMENT")) {
              int count = attachmentCounts.getOrDefault(key, 0);
              int min = Math.max(required.contains(key) ? 1 : 0, field.path("minCount").asInt(0));
              if (count < min || count > field.path("maxCount").asInt(20))
                fail("payload.formValues." + key, "Attachment count outside field limits");
            } else if (required.contains(key) && empty(values.path(key)))
              fail("payload.formValues." + key, "Required field");
          });
    }
    return ((ObjectNode) values).deepCopy();
  }

  private static void validateValue(JsonNode field, JsonNode value, String path, boolean optional) {
    if (optional && empty(value)) {
      if (!value.isMissingNode() && !value.isNull() && !value.isTextual())
        fail(path, "Expected text value");
      return;
    }
    String type = field.path("type").asText();
    switch (type) {
      case "SINGLE_LINE", "MULTI_LINE" -> {
        String s =
            text(
                value,
                field.path("maxLength").asInt(type.equals("SINGLE_LINE") ? 200 : 2000),
                false,
                path);
        if (s.codePointCount(0, s.length()) < field.path("minLength").asInt(0)
            || (type.equals("SINGLE_LINE") && (s.contains("\n") || s.contains("\r"))))
          fail(path, "Text outside field limits");
      }
      case "NUMBER" -> {
        int precision =
            field
                .path("precision")
                .asInt("MONEY".equals(field.path("numericKind").asText()) ? 2 : 6);
        BigDecimal number = decimal(value, path, precision);
        if ((field.has("min") && number.compareTo(new BigDecimal(field.get("min").asText())) < 0)
            || (field.has("max")
                && number.compareTo(new BigDecimal(field.get("max").asText())) > 0))
          fail(path, "Number outside field limits");
      }
      case "DATE" -> {
        LocalDate d = date(value, path);
        if ((field.has("minDate") && d.isBefore(LocalDate.parse(field.get("minDate").asText())))
            || (field.has("maxDate") && d.isAfter(LocalDate.parse(field.get("maxDate").asText()))))
          fail(path, "Date outside field limits");
      }
      case "SELECT" -> {
        text(value, 80, true, path);
        boolean found = false;
        for (JsonNode option : field.path("options")) if (option.equals(value)) found = true;
        if (!found) fail(path, "Unknown selection");
      }
      default -> fail(path, "Attachment values must use bindings");
    }
  }

  private static int compare(JsonNode field, JsonNode left, JsonNode right) {
    return switch (field.path("type").asText()) {
      case "NUMBER" -> new BigDecimal(left.asText()).compareTo(new BigDecimal(right.asText()));
      case "DATE" -> LocalDate.parse(left.asText()).compareTo(LocalDate.parse(right.asText()));
      default -> left.asText().compareTo(right.asText());
    };
  }

  private static void integerRange(JsonNode field, String min, String max, int cap) {
    for (String name : List.of(min, max))
      if (field.has(name)
          && (!field.get(name).isIntegralNumber()
              || !field.get(name).canConvertToInt()
              || field.get(name).intValue() < 0
              || field.get(name).intValue() > cap))
        fail("definition.fields." + name, "Invalid bounded integer");
    if (field.path(min).asInt(0) > field.path(max).asInt(cap))
      fail("definition.fields." + min, "Inverted range");
  }

  private static BigDecimal decimal(JsonNode value, String path, int precision) {
    if (!value.isTextual() || !value.asText().matches("-?(0|[1-9][0-9]{0,12})(\\.[0-9]{1,6})?")) {
      fail(path, "Expected plain decimal string");
    }
    BigDecimal number = new BigDecimal(value.asText());
    if (number.scale() > precision || number.abs().compareTo(new BigDecimal("10000000")) > 0)
      fail(path, "Number precision or range exceeded");
    return number;
  }

  private static LocalDate date(JsonNode value, String path) {
    if (!value.isTextual() || !value.asText().matches("[0-9]{4}-[0-9]{2}-[0-9]{2}"))
      fail(path, "Expected ISO date");
    try {
      return LocalDate.parse(value.asText());
    } catch (DateTimeParseException ex) {
      fail(path, "Invalid date");
      return LocalDate.MIN;
    }
  }

  public static String text(JsonNode value, int max, boolean required, String path) {
    if (!value.isTextual()) fail(path, "Expected text");
    String text = value.asText();
    if (text.codePointCount(0, text.length()) > max || (required && text.isBlank()))
      fail(path, "Text length invalid");
    return text;
  }

  public static String id(JsonNode value, String path) {
    String id = text(value, 20, true, path);
    if (!id.matches("[1-9][0-9]{0,19}")
        || new java.math.BigInteger(id).compareTo(new java.math.BigInteger("18446744073709551615"))
            > 0) fail(path, "Invalid identifier");
    return id;
  }

  private static boolean empty(JsonNode value) {
    return value.isMissingNode()
        || value.isNull()
        || (value.isTextual() && value.asText().isBlank());
  }

  private static void object(JsonNode node, String path) {
    if (!node.isObject()) fail(path, "Expected object");
  }

  public static void keys(JsonNode node, Set<String> allowed, String path) {
    Iterator<String> names = node.fieldNames();
    while (names.hasNext()) if (!allowed.contains(names.next())) fail(path, "Unknown property");
  }

  public static void fail(String path, String message) {
    throw new FixedBusinessFailure(
        400, "INVALID_CUSTOM_FORM", List.of(new FixedBusinessFailure.FieldError(path, message)));
  }
}
