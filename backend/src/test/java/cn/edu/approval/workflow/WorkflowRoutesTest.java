package cn.edu.approval.workflow;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import cn.edu.approval.identity.AuthFailure;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class WorkflowRoutesTest {
  private final ObjectMapper mapper = new ObjectMapper();

  private ObjectNode policy() throws Exception {
    return (ObjectNode)
        mapper.readTree(
            """
      {"schemaVersion":1,"purchaseThreshold":"5000.00","travelThreshold":"20000.00","reimbursementThreshold":"5000.00","timeoutHours":24,"maxFileBytes":"10485760","maxFiles":20,"maxTotalBytes":"104857600","finance":{"primaryUserId":"20","backupUserId":"21"},"enterprise":{"primaryUserId":"30","backupUserId":"31"},"departments":[{"departmentId":"1","backupUserId":"11"}]}
      """);
  }

  private WorkflowRoutes routes(String disabled) {
    return routes(disabled, "", "11");
  }

  private WorkflowRoutes routes(String disabled, String wrongDepartment, String withoutRole) {
    JdbcTemplate jdbc =
        mock(
            JdbcTemplate.class,
            invocation -> {
              String method = invocation.getMethod().getName();
              Object[] args = invocation.getArguments();
              if (method.equals("queryForList")) {
                String sql = (String) args[0];
                String user = args.length > 1 ? String.valueOf(args[1]) : "";
                if (sql.contains("FROM department"))
                  return List.of(Map.of("manager_user_id", "10"));
                assertTrue(sql.contains("status='ACTIVE' AND must_change_password=0"));
                if (user.equals(disabled)) return List.of();
                return List.of(
                    Map.of(
                        "id",
                        user,
                        "name",
                        "审批人" + user,
                        "department_id",
                        user.equals(wrongDepartment) ? "2" : "1"));
              }
              if (method.equals("queryForObject"))
                return withoutRole.equals(String.valueOf(args[2])) ? 0L : 1L;
              return null;
            });
    return new WorkflowRoutes(jdbc, mapper);
  }

  @Test
  void allFixedTypesAlwaysIncludeFinanceAndStrictThreshold() throws Exception {
    var resolver = routes("");
    var p = policy();
    for (String type : List.of("PURCHASE", "TRAVEL", "REIMBURSEMENT")) {
      String threshold = type.equals("TRAVEL") ? "20000.00" : "5000.00";
      var equal = resolver.resolve(p, "99", "1", type, threshold, null);
      assertEquals(
          List.of("DEPT_HEAD", "FINANCE_APPROVER"),
          equal.stream().map(WorkflowRoutes.Node::kind).toList());
      var high =
          resolver.resolve(
              p, "99", "1", type, type.equals("TRAVEL") ? "20000.01" : "5000.01", null);
      assertEquals("ENTERPRISE_HEAD", high.get(2).kind());
    }
  }

  @Test
  void selfReviewUsesBackupOnlyForPrimaryApplicant() throws Exception {
    var nodes = routes("").resolve(policy(), "10", "1", "PURCHASE", "1.00", null);
    assertEquals("11", nodes.get(0).approverId());
    assertEquals(
        "PRIMARY_IS_APPLICANT", nodes.get(0).snapshot().path("selectionReason").textValue());
    var finance = routes("").resolve(policy(), "20", "1", "TRAVEL", "0.00", null);
    assertEquals("21", finance.get(1).approverId());
  }

  @Test
  void departmentBackupNeedsLocalActiveAccountButNotManagerRole() throws Exception {
    var resolver = routes(""); // User 11 has no approval role, matching an ordinary local employee.
    var p = policy();
    assertDoesNotThrow(() -> resolver.validatePolicy(p));
    var fixed = resolver.resolve(p, "10", "1", "PURCHASE", "1.00", null);
    assertEquals("11", fixed.get(0).approverId());
    assertEquals("DEPT_HEAD", fixed.get(0).kind());
    var definition =
        mapper.readTree(
            """
            {"nodes":[{"key":"one","name":"部门","kind":"DEPARTMENT_HEAD"},{"key":"two","name":"财务","kind":"USER","userId":"20"}]}
            """);
    assertEquals(
        "11", resolver.resolve(p, "10", "1", "CUSTOM", null, definition).get(0).approverId());
    assertDoesNotThrow(() -> resolver.assignee("11", "DEPT_HEAD", "1"));
    assertThrows(AuthFailure.class, () -> resolver.assignee("11", "FINANCE_APPROVER", null));
    assertThrows(AuthFailure.class, () -> resolver.assignee("11", "USER", null));
  }

  @Test
  void departmentBackupStillRejectsUnavailableForeignOrSamePerson() throws Exception {
    var p = policy();
    for (var resolver : List.of(routes("11"), routes("", "11", "11"))) {
      assertThrows(AuthFailure.class, () -> resolver.validatePolicy(p));
      assertThrows(
          AuthFailure.class, () -> resolver.resolve(p, "10", "1", "PURCHASE", "1.00", null));
      assertThrows(AuthFailure.class, () -> resolver.assignee("11", "DEPT_HEAD", "1"));
    }
    ((ObjectNode) p.path("departments").get(0)).put("backupUserId", "10");
    assertThrows(AuthFailure.class, () -> routes("").validatePolicy(p));
    assertThrows(
        AuthFailure.class, () -> routes("").resolve(p, "10", "1", "PURCHASE", "1.00", null));
  }

  @Test
  void primaryFinanceAndEnterpriseRolesRemainRequired() throws Exception {
    var p = policy();
    for (String withoutRole : List.of("10", "20", "21", "30", "31")) {
      var resolver = routes("", "", withoutRole);
      assertThrows(AuthFailure.class, () -> resolver.validatePolicy(p));
      assertThrows(
          AuthFailure.class, () -> resolver.resolve(p, "10", "1", "PURCHASE", "5000.01", null));
    }
  }

  @Test
  void invalidPrimaryCannotBeHiddenByBackup() throws Exception {
    var p = policy();
    assertThrows(
        AuthFailure.class, () -> routes("10").resolve(p, "99", "1", "PURCHASE", "1.00", null));
    assertThrows(
        AuthFailure.class, () -> routes("11").resolve(p, "99", "1", "PURCHASE", "1.00", null));
  }

  @Test
  void specifiedSelfIsRejectedAndDuplicatePersonStaysSequential() throws Exception {
    var p = policy();
    var definition =
        mapper.readTree(
            """
      {"nodes":[{"key":"one","name":"一","kind":"USER","userId":"20"},{"key":"two","name":"二","kind":"USER","userId":"20"}]}
      """);
    assertThrows(
        AuthFailure.class, () -> routes("").resolve(p, "20", "1", "CUSTOM", null, definition));
    var nodes = routes("").resolve(p, "99", "1", "CUSTOM", null, definition);
    assertEquals(2, nodes.size());
    assertEquals("20", nodes.get(1).approverId());
  }

  @Test
  void policyBoundsAndUnknownFieldsAreRejected() throws Exception {
    var p = policy();
    routes("").validatePolicy(p);
    p.put("timeoutHours", 0);
    assertThrows(AuthFailure.class, () -> routes("").validatePolicy(p));
    var unknown = policy().put("script", "evil");
    assertThrows(AuthFailure.class, () -> routes("").validatePolicy(unknown));
    var excess = policy().put("maxFiles", 21);
    assertThrows(AuthFailure.class, () -> routes("").validatePolicy(excess));
    var exponent = policy().put("purchaseThreshold", "5e3");
    assertThrows(AuthFailure.class, () -> routes("").validatePolicy(exponent));
  }

  @Test
  void policyMayRetireDepartmentMappingButSubmissionMustStillResolveIt() throws Exception {
    var retired = policy();
    retired.putArray("departments");
    routes("").validatePolicy(retired);
    assertThrows(
        AuthFailure.class, () -> routes("").resolve(retired, "99", "1", "PURCHASE", "1.00", null));
    var duplicate = policy();
    ((com.fasterxml.jackson.databind.node.ArrayNode) duplicate.path("departments"))
        .add(duplicate.path("departments").get(0).deepCopy());
    assertThrows(AuthFailure.class, () -> routes("").validatePolicy(duplicate));
  }

  @Test
  void applicationNumberUsesBeijingDateAndTwentyDigitId() {
    Clock clock = Clock.fixed(Instant.parse("2026-11-30T16:00:00Z"), ZoneOffset.UTC);
    assertEquals(
        "CG-20261201-00009007199254740993",
        WorkflowService.number("PURCHASE", "9007199254740993", clock));
    assertEquals(
        "ZD-20261201-18446744073709551615",
        WorkflowService.number("CUSTOM", "18446744073709551615", clock));
  }

  @Test
  void inputRejectsOverflowBadUuidAndVersionOverflow() {
    assertThrows(AuthFailure.class, () -> WorkflowInput.id("18446744073709551616"));
    assertThrows(AuthFailure.class, () -> WorkflowInput.id("01"));
    assertThrows(AuthFailure.class, () -> WorkflowInput.key("1-1-1-1-1"));
    assertThrows(
        AuthFailure.class,
        () ->
            WorkflowInput.version(
                Map.of("row_version", "18446744073709551615"),
                "row_version",
                "18446744073709551615"));
  }
}
