package cn.edu.approval.custom;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cn.edu.approval.application.FixedBusinessFailure;
import cn.edu.approval.common.BusinessAccess;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

class TemplatePeopleTest {
  private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
  private final ObjectMapper mapper = new ObjectMapper();
  private final TemplateService service =
      new TemplateService(
          jdbc,
          mock(BusinessAccess.class),
          mapper,
          new CustomSchemaValidator(),
          mock(CustomFormService.class),
          Clock.systemUTC(),
          mock(PlatformTransactionManager.class));

  private JsonNode definition() throws Exception {
    return mapper.readTree(
        "{\"nodes\":[{\"kind\":\"USER\",\"userId\":\"8\"},{\"kind\":\"DEPARTMENT_HEAD\"}]}");
  }

  private void policy(String departments) {
    when(jdbc.queryForList(anyString()))
        .thenReturn(List.of(Map.of("definition", "{\"departments\":" + departments + "}")));
  }

  @BeforeEach
  void eligiblePeople() {
    when(jdbc.queryForObject(contains("u.must_change_password=0"), eq(Long.class), eq("8")))
        .thenReturn(1L);
    when(jdbc.queryForList(contains("u.must_change_password=0"), eq("3")))
        .thenReturn(List.of(Map.of("manager_user_id", 10L)));
    when(jdbc.queryForObject(
            contains("u.must_change_password=0"), eq(Long.class), eq("11"), eq("3")))
        .thenReturn(1L);
    policy("[{\"departmentId\":\"3\",\"backupUserId\":\"11\"}]");
  }

  @Test
  void validatesRelevantPairWithoutImposingOtherDepartmentOrGlobalPolicyRequirements()
      throws Exception {
    policy(
        "[{\"departmentId\":\"3\",\"backupUserId\":\"11\"},{\"departmentId\":\"99\",\"backupUserId\":\"invalid\"}]");
    assertDoesNotThrow(() -> service.validatePeople(definition(), List.of("3")));
    verify(jdbc).queryForObject(contains("u.department_id=?"), eq(Long.class), eq("11"), eq("3"));
  }

  @Test
  void missingPublishedPolicyRejectsDepartmentNode() {
    when(jdbc.queryForList(anyString())).thenReturn(List.of());
    assertThrows(
        FixedBusinessFailure.class, () -> service.validatePeople(definition(), List.of("3")));
  }

  @Test
  void missingOrDuplicateDepartmentBackupRejected() {
    policy("[]");
    assertThrows(
        FixedBusinessFailure.class, () -> service.validatePeople(definition(), List.of("3")));
    policy(
        "[{\"departmentId\":\"3\",\"backupUserId\":\"11\"},{\"departmentId\":\"3\",\"backupUserId\":\"12\"}]");
    assertThrows(
        FixedBusinessFailure.class, () -> service.validatePeople(definition(), List.of("3")));
  }

  @Test
  void primaryAndBackupMustDiffer() {
    policy("[{\"departmentId\":\"3\",\"backupUserId\":\"10\"}]");
    assertThrows(
        FixedBusinessFailure.class, () -> service.validatePeople(definition(), List.of("3")));
  }

  @Test
  void localBackupDoesNotNeedExclusiveManagerRole() throws Exception {
    when(jdbc.queryForObject(
            argThat(sql -> sql != null && sql.contains("user_role")),
            eq(Long.class),
            eq("11"),
            eq("3")))
        .thenReturn(0L);
    assertDoesNotThrow(() -> service.validatePeople(definition(), List.of("3")));
    verify(jdbc)
        .queryForObject(
            eq(
                "SELECT COUNT(*) FROM `user` u WHERE u.id=? AND u.department_id=? AND u.status='ACTIVE' AND u.must_change_password=0"),
            eq(Long.class),
            eq("11"),
            eq("3"));
  }

  @Test
  void disabledForcedPasswordOrWrongDepartmentBackupRejected() {
    when(jdbc.queryForObject(
            contains("u.must_change_password=0"), eq(Long.class), eq("11"), eq("3")))
        .thenReturn(0L);
    assertThrows(
        FixedBusinessFailure.class, () -> service.validatePeople(definition(), List.of("3")));
  }

  @Test
  void unavailablePrimaryIsNotMaskedByBackup() {
    when(jdbc.queryForList(contains("u.must_change_password=0"), eq("3"))).thenReturn(List.of());
    assertThrows(
        FixedBusinessFailure.class, () -> service.validatePeople(definition(), List.of("3")));
    verify(jdbc, never()).queryForObject(anyString(), eq(Long.class), eq("11"), eq("3"));
  }

  @Test
  void forcedPasswordSpecifiedApproverRejected() {
    when(jdbc.queryForObject(contains("u.must_change_password=0"), eq(Long.class), eq("8")))
        .thenReturn(0L);
    assertThrows(
        FixedBusinessFailure.class, () -> service.validatePeople(definition(), List.of("3")));
  }

  @Test
  void allSpecifiedNodesDoNotRequireIrrelevantDepartmentPolicy() throws Exception {
    JsonNode users =
        mapper.readTree(
            "{\"nodes\":[{\"kind\":\"USER\",\"userId\":\"8\"},{\"kind\":\"USER\",\"userId\":\"8\"}]}");
    assertDoesNotThrow(() -> service.validatePeople(users, List.of("3")));
    verify(jdbc, never()).queryForList(anyString());
  }
}
