package cn.edu.approval.custom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import cn.edu.approval.application.FixedBusinessFailure;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Map;
import org.junit.jupiter.api.Test;

class CustomSchemaValidatorTest {
  private final ObjectMapper mapper = new ObjectMapper();
  private final CustomSchemaValidator validator = new CustomSchemaValidator();

  private ObjectNode definition() throws Exception {
    return (ObjectNode)
        mapper.readTree(
            """
        {"schemaVersion":1,"fields":[
          {"key":"device","label":"设备","type":"SINGLE_LINE","required":true,"maxLength":80},
          {"key":"purpose","label":"用途","type":"MULTI_LINE","required":false},
          {"key":"quantity","label":"数量","type":"NUMBER","required":true,"min":"1","max":"100","precision":0},
          {"key":"returnDate","label":"归还日","type":"DATE","required":true},
          {"key":"location","label":"场所","type":"SELECT","required":false,"options":["内部","外借"]},
          {"key":"proof","label":"凭证","type":"ATTACHMENT","required":false,"maxCount":2}
        ],"nodes":[{"key":"department","name":"部门审批","kind":"DEPARTMENT_HEAD"},{"key":"asset","name":"资产审批","kind":"USER","userId":"9007199254740993"}],
        "rules":[{"fieldKey":"proof","conditions":[{"fieldKey":"location","operator":"EQ","value":"外借"}]}]}
        """);
  }

  private JsonNode values(String fields) throws Exception {
    return mapper.readTree("{\"formValues\":" + fields + "}");
  }

  @Test
  void publishesSixTypesAndUsesExactLargeIdentifier() throws Exception {
    assertEquals(
        "9007199254740993",
        validator.validateDefinition(definition()).path("nodes").get(1).path("userId").asText());
  }

  @Test
  void incompleteDraftAllowedButCompleteRequired() throws Exception {
    assertEquals(0, validator.validateValues(definition(), values("{}"), false, Map.of()).size());
    assertThrows(
        FixedBusinessFailure.class,
        () -> validator.validateValues(definition(), values("{}"), true, Map.of()));
  }

  @Test
  void completeInternalFormNeedsNoOptionalAttachment() throws Exception {
    var result =
        validator.validateValues(
            definition(),
            values(
                "{\"device\":\"投影仪\",\"quantity\":\"2\",\"returnDate\":\"2026-12-01\",\"location\":\"内部\"}"),
            true,
            Map.of());
    assertEquals("2", result.path("quantity").asText());
  }

  @Test
  void conditionalAttachmentRequiredAndBounded() throws Exception {
    var payload =
        values(
            "{\"device\":\"投影仪\",\"quantity\":\"2\",\"returnDate\":\"2026-12-01\",\"location\":\"外借\"}");
    assertThrows(
        FixedBusinessFailure.class,
        () -> validator.validateValues(definition(), payload, true, Map.of()));
    validator.validateValues(definition(), payload, true, Map.of("proof", 1));
    assertThrows(
        FixedBusinessFailure.class,
        () -> validator.validateValues(definition(), payload, true, Map.of("proof", 3)));
  }

  @Test
  void missingReferenceMakesNotEqualFalse() throws Exception {
    var schema = definition();
    ((ObjectNode) schema.path("rules").get(0).path("conditions").get(0)).put("operator", "NE");
    validator.validateValues(
        schema,
        values("{\"device\":\"投影仪\",\"quantity\":\"2\",\"returnDate\":\"2026-12-01\"}"),
        true,
        Map.of());
  }

  @Test
  void invalidTypesAreNotCoercedEvenInDraft() throws Exception {
    for (String fields :
        new String[] {
          "{\"quantity\":2}",
          "{\"quantity\":\"2.0\"}",
          "{\"quantity\":\"1e2\"}",
          "{\"returnDate\":\"2026-02-30\"}",
          "{\"location\":\"不存在\"}",
          "{\"device\":false}",
          "{\"proof\":[\"1\"]}",
          "{\"applicantId\":\"1\"}"
        }) {
      assertThrows(
          FixedBusinessFailure.class,
          () -> validator.validateValues(definition(), values(fields), false, Map.of()));
    }
  }

  @Test
  void unknownAndWrongTypeConstraintsRejected() throws Exception {
    var schema = definition();
    ((ObjectNode) schema.path("fields").get(0)).put("min", "1");
    assertThrows(FixedBusinessFailure.class, () -> validator.validateDefinition(schema));
    var unsupported = definition();
    unsupported.put("schemaVersion", 2);
    assertThrows(FixedBusinessFailure.class, () -> validator.validateDefinition(unsupported));
    unsupported.put("schemaVersion", 4294967297L);
    assertThrows(FixedBusinessFailure.class, () -> validator.validateDefinition(unsupported));
    var overflowPrecision = definition();
    ((ObjectNode) overflowPrecision.path("fields").get(2)).put("precision", 4294967296L);
    assertThrows(FixedBusinessFailure.class, () -> validator.validateDefinition(overflowPrecision));
  }

  @Test
  void reservedDuplicateKeysAndCyclicGraphPropertiesRejected() throws Exception {
    var reserved = definition();
    ((ObjectNode) reserved.path("fields").get(0)).put("key", "applicantId");
    assertThrows(FixedBusinessFailure.class, () -> validator.validateDefinition(reserved));
    var duplicate = definition();
    ((ObjectNode) duplicate.path("fields").get(1)).put("key", "device");
    assertThrows(FixedBusinessFailure.class, () -> validator.validateDefinition(duplicate));
    var cycle = definition();
    ((ObjectNode) cycle.path("nodes").get(0)).put("next", "department");
    assertThrows(FixedBusinessFailure.class, () -> validator.validateDefinition(cycle));
  }

  @Test
  void wrongOperatorAndAttachmentReferencesRejected() throws Exception {
    var schema = definition();
    ((ObjectNode) schema.path("rules").get(0).path("conditions").get(0)).put("operator", "GT");
    assertThrows(FixedBusinessFailure.class, () -> validator.validateDefinition(schema));
    var attachment = definition();
    ((ObjectNode) attachment.path("rules").get(0).path("conditions").get(0))
        .put("fieldKey", "proof");
    assertThrows(FixedBusinessFailure.class, () -> validator.validateDefinition(attachment));
  }

  @Test
  void onlyEightAndConditionsAllowed() throws Exception {
    var schema = definition();
    var conditions =
        (com.fasterxml.jackson.databind.node.ArrayNode)
            schema.path("rules").get(0).path("conditions");
    JsonNode condition = conditions.get(0).deepCopy();
    for (int i = 1; i < 8; i++) conditions.add(condition.deepCopy());
    validator.validateDefinition(schema);
    conditions.add(condition.deepCopy());
    assertThrows(FixedBusinessFailure.class, () -> validator.validateDefinition(schema));
  }

  @Test
  void allFieldsTypeCheckedBeforeRuleEvaluation() throws Exception {
    var failure =
        assertThrows(
            FixedBusinessFailure.class,
            () ->
                validator.validateValues(
                    definition(),
                    values("{\"quantity\":\"bad\",\"location\":\"外借\"}"),
                    true,
                    Map.of()));
    assertEquals("payload.formValues.quantity", failure.fieldErrors().get(0).path());
  }
}
