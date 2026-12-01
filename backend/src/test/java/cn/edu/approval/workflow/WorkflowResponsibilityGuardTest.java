package cn.edu.approval.workflow;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

import cn.edu.approval.identity.AuthFailure;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class WorkflowResponsibilityGuardTest {
  private WorkflowResponsibilityGuard guard(boolean assigned) {
    JdbcTemplate jdbc =
        mock(
            JdbcTemplate.class,
            invocation -> {
              if (!invocation.getMethod().getName().equals("queryForObject")) return null;
              Object[] args = invocation.getArguments();
              if (args[1] == String.class)
                return "{\"departments\":[{\"departmentId\":\"1\",\"backupUserId\":\"11\"}]}";
              if (assigned && args[0].toString().contains("FROM instance_node")) return 1L;
              return 0L;
            });
    return new WorkflowResponsibilityGuard(jdbc, new ObjectMapper());
  }

  @Test
  void ordinaryConfiguredBackupRemainsProtectedWithoutManagerOrApprovalRole() {
    var guard = guard(false);
    AuthFailure failure = assertThrows(AuthFailure.class, () -> guard.requireUserClear("11", "1"));
    assertEquals("USER_HAS_RESPONSIBILITIES", failure.code());
    assertDoesNotThrow(() -> guard.requireUserClear("12", "1"));
    assertDoesNotThrow(() -> guard.requireUserClear("11", null));
  }

  @Test
  void assignedBackupRemainsProtectedAfterPolicyRetirement() {
    assertThrows(AuthFailure.class, () -> guard(true).requireUserClear("11", null));
  }

  @Test
  void configuredBackupMappingStillProtectsItsDepartment() {
    assertThrows(AuthFailure.class, () -> guard(false).requireDepartmentClear("1", "1"));
    assertDoesNotThrow(() -> guard(false).requireDepartmentClear("2", "1"));
  }
}
