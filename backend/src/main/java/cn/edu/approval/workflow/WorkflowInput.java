package cn.edu.approval.workflow;

import cn.edu.approval.identity.AuthFailure;
import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigInteger;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

final class WorkflowInput {
  static final BigInteger MAX = new BigInteger("18446744073709551615");

  private WorkflowInput() {}

  static String id(String value) {
    if (value == null
        || !value.matches("[1-9][0-9]{0,19}")
        || new BigInteger(value).compareTo(MAX) > 0) throw invalid();
    return value;
  }

  static String text(JsonNode body, String name) {
    if (!body.path(name).isTextual()) throw invalid();
    return body.path(name).textValue();
  }

  static String opinion(JsonNode body, String name, boolean required) {
    String value = body.has(name) ? text(body, name) : "";
    if (value.codePointCount(0, value.length()) > 2000
        || value.codePoints().anyMatch(c -> c == 0 || (c >= 0xD800 && c <= 0xDFFF))
        || (required && value.isBlank())) throw invalid();
    return value;
  }

  static void fields(JsonNode body, Set<String> names) {
    if (body == null || !body.isObject()) throw invalid();
    body.fieldNames()
        .forEachRemaining(
            k -> {
              if (!names.contains(k)) throw invalid();
            });
  }

  static String key(String value) {
    try {
      if (value == null || !UUID.fromString(value).toString().equalsIgnoreCase(value))
        throw invalid();
      return value.toLowerCase(java.util.Locale.ROOT);
    } catch (IllegalArgumentException ex) {
      throw invalid();
    }
  }

  static void version(Map<String, Object> row, String column, String expected) {
    id(expected);
    if (!expected.equals(String.valueOf(row.get(column))) || MAX.equals(new BigInteger(expected)))
      throw conflict();
  }

  static String string(Map<String, Object> row, String key) {
    return row.get(key) == null ? null : row.get(key).toString();
  }

  static String utc(Object value) {
    if (value instanceof java.sql.Timestamp t)
      return t.toLocalDateTime().toInstant(ZoneOffset.UTC).toString();
    if (value instanceof LocalDateTime t) return t.toInstant(ZoneOffset.UTC).toString();
    return value == null ? null : value.toString();
  }

  static AuthFailure invalid() {
    return new AuthFailure(400, "INVALID_WORKFLOW_INPUT", 0);
  }

  static AuthFailure conflict() {
    return new AuthFailure(409, "WORKFLOW_CONFLICT", 0);
  }

  static AuthFailure missing() {
    return new AuthFailure(404, "APPLICATION_NOT_FOUND", 0);
  }

  static AuthFailure forbidden() {
    return new AuthFailure(403, "WORKFLOW_ACTION_FORBIDDEN", 0);
  }

  static AuthFailure unavailable() {
    return new AuthFailure(503, "DATABASE_TEMPORARILY_UNAVAILABLE", 0);
  }
}
