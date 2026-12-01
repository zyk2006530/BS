package cn.edu.approval.custom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import cn.edu.approval.application.FixedBusinessFailure;
import cn.edu.approval.common.BusinessAccess;
import cn.edu.approval.identity.AuthFailure;
import cn.edu.approval.identity.AuthPrincipal;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class CustomFormServiceTest {
  private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
  private final BusinessAccess access = mock(BusinessAccess.class);
  private final ObjectMapper mapper = new ObjectMapper();
  private final AuthPrincipal principal = new AuthPrincipal("7", "12", "ACTIVE", false, "WEB");
  private final CustomFormService service =
      new CustomFormService(jdbc, access, mapper, new CustomSchemaValidator());

  @BeforeEach
  void publishedVersion() {
    String definition =
        """
      {"schemaVersion":1,"fields":[{"key":"device","label":"设备","type":"SINGLE_LINE","required":true}],
       "nodes":[{"key":"dept","name":"部门审批","kind":"DEPARTMENT_HEAD"},{"key":"asset","name":"资产审批","kind":"USER","userId":"7"}],"rules":[]}
      """;
    when(jdbc.queryForList(anyString(), eq("1")))
        .thenReturn(
            List.of(Map.of("schema_version", 1, "template_id", "2", "definition", definition)));
    when(access.requireActive(principal)).thenReturn(Map.of("department_id", 3L));
    when(jdbc.queryForObject(anyString(), eq(Long.class), eq("2"), eq(3L))).thenReturn(1L);
  }

  @Test
  void draftDoesNotCheckCurrentEnabledOrRequired() throws Exception {
    assertEquals(
        0,
        service
            .validateDraft("1", mapper.readTree("{\"formValues\":{}}"))
            .path("formValues")
            .size());
  }

  @Test
  void cannotMoveDraftToDifferentVersion() throws Exception {
    assertThrows(
        FixedBusinessFailure.class,
        () ->
            service.validateDraft(
                "1", mapper.readTree("{\"templateVersionId\":\"3\",\"formValues\":{}}")));
  }

  @Test
  void explicitApplicantIsRejectedNotSubstituted() throws Exception {
    AuthFailure failure =
        assertThrows(
            AuthFailure.class,
            () ->
                service.validateSubmit(
                    principal,
                    "1",
                    "借用",
                    "",
                    mapper.readTree("{\"formValues\":{\"device\":\"投影仪\"}}"),
                    List.of()));
    assertEquals("SELF_APPROVAL_FORBIDDEN", failure.code());
  }

  @Test
  void disabledOrInapplicableCurrentTemplateRejectsOldVersionSubmission() {
    when(jdbc.queryForObject(anyString(), eq(Long.class), eq("2"), eq(3L))).thenReturn(0L);
    AuthFailure failure =
        assertThrows(AuthFailure.class, () -> service.requireCreatable(principal, "1"));
    assertEquals("TEMPLATE_NOT_APPLICABLE", failure.code());
  }

  @Test
  void textFieldsCannotBeAttachmentTargets() {
    assertThrows(FixedBusinessFailure.class, () -> service.validateAttachmentField("1", "device"));
    assertThrows(FixedBusinessFailure.class, () -> service.validateAttachmentField("1", "unknown"));
  }
}
