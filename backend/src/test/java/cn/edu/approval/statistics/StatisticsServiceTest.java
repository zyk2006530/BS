package cn.edu.approval.statistics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import cn.edu.approval.common.BusinessAccess;
import cn.edu.approval.identity.AuthFailure;
import cn.edu.approval.identity.AuthPrincipal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;

class StatisticsServiceTest {
  private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
  private final BusinessAccess access = mock(BusinessAccess.class);
  private final PlatformTransactionManager manager = mock(PlatformTransactionManager.class);
  private final AuthPrincipal actor = new AuthPrincipal("7", "9", "ACTIVE", false, "MINI_PROGRAM");
  private StatisticsService service;

  @BeforeEach
  void setup() {
    when(manager.getTransaction(any(TransactionDefinition.class)))
        .thenReturn(mock(TransactionStatus.class));
    when(access.requireActive(actor)).thenReturn(Map.of("id", "7", "department_id", "2"));
    when(jdbc.queryForObject(anyString(), eq(Long.class), any(Object[].class))).thenReturn(0L);
    service =
        new StatisticsService(
            jdbc,
            access,
            Clock.fixed(Instant.parse("2026-12-01T00:00:00Z"), ZoneOffset.UTC),
            manager);
  }

  @Test
  void duplicateQueryParametersCannotSilentlyChooseAnAuthorizationScope() {
    var mocked = mock(StatisticsService.class);
    var filters = new org.springframework.util.LinkedMultiValueMap<String, String>();
    filters.add("scope", "PERSONAL");
    filters.add("scope", "ENTERPRISE");
    assertThatThrownBy(() -> new StatisticsController(mocked).get(actor, filters))
        .isInstanceOf(AuthFailure.class)
        .extracting("status")
        .isEqualTo(400);
    verifyNoInteractions(mocked);
  }

  @Test
  void datesUseBeijingMidnightAndExplicitOffsetsKeepInstant() {
    assertThat(StatisticsService.boundary("2026-12-01"))
        .isEqualTo(LocalDateTime.parse("2026-11-30T16:00:00"));
    assertThat(StatisticsService.boundary("2026-12-01T00:00:00+08:00"))
        .isEqualTo(StatisticsService.boundary("2026-12-01"));
    assertThat(StatisticsService.boundary(null)).isNull();
    for (String bad :
        List.of(
            "2026-02-30",
            "2026-12-01T00:00:00",
            "",
            "2026-13-01",
            "+10000-01-01T00:00:00Z",
            "0001-01-01",
            "2026-12-01T00:00:00.0000001Z"))
      assertThatThrownBy(() -> StatisticsService.boundary(bad)).isInstanceOf(AuthFailure.class);
  }

  @Test
  void strictFiltersRejectBeforeDatabase() {
    for (var filters :
        List.of(
            Map.of("applicantId", "8"),
            Map.of("scope", "ADMIN"),
            Map.of("departmentId", "2"),
            Map.of("scope", "DEPARTMENT", "departmentId", "01"),
            Map.of("submittedFrom", "2026-12-02", "submittedTo", "2026-12-01"),
            Map.of("submittedFrom", "2026-12-01", "submittedTo", "2026-12-01")))
      assertThatThrownBy(() -> service.get(actor, filters))
          .isInstanceOf(AuthFailure.class)
          .extracting("status")
          .isEqualTo(400);
    verifyNoInteractions(jdbc, access);
  }

  @Test
  void currentStateCountsAndFrozenAmountsAreSeparatedAndCustomHasNoAmount() {
    when(jdbc.queryForList(anyString(), any(Object[].class)))
        .thenReturn(
            List.of(
                Map.of(
                    "type",
                    "PURCHASE",
                    "status",
                    "APPROVED",
                    "total",
                    2L,
                    "approved_amount",
                    "123.45"),
                Map.of(
                    "type",
                    "TRAVEL",
                    "status",
                    "APPROVED",
                    "total",
                    1L,
                    "approved_amount",
                    "20.00"),
                Map.of(
                    "type",
                    "REIMBURSEMENT",
                    "status",
                    "APPROVED",
                    "total",
                    1L,
                    "approved_amount",
                    "30.01"),
                Map.of(
                    "type",
                    "REIMBURSEMENT",
                    "status",
                    "REJECTED",
                    "total",
                    1L,
                    "approved_amount",
                    "0.00"),
                Map.of(
                    "type",
                    "CUSTOM",
                    "status",
                    "APPROVED",
                    "total",
                    1L,
                    "approved_amount",
                    "9999.00")));
    var out =
        service.get(actor, Map.of("submittedFrom", "2026-12-01", "submittedTo", "2026-12-02"));
    assertThat(out.get("submittedTotal")).isEqualTo("6");
    assertThat(out.get("statusCounts"))
        .isEqualTo(Map.of("IN_REVIEW", "0", "APPROVED", "5", "REJECTED", "1", "WITHDRAWN", "0"));
    assertThat(out.get("approvedAmounts"))
        .isEqualTo(
            Map.of(
                "purchaseExpected", "123.45", "travelBudget", "20.00", "reimbursement", "30.01"));
    assertThat(out.get("submittedFrom")).isEqualTo("2026-11-30T16:00:00Z");
    assertThat(out.get("submittedTo")).isEqualTo("2026-12-01T16:00:00Z");
    assertThat(out.get("canDrillDown")).isEqualTo(false);
    ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
    ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
    verify(jdbc).queryForList(sql.capture(), args.capture());
    assertThat(sql.getValue())
        .contains(
            "a.applicant_id=?",
            "a.submitted_at>=?",
            "a.submitted_at<?",
            "a.status<>'DRAFT'",
            "a.type<>'CUSTOM'")
        .doesNotContain("READ_BODY");
    assertThat(args.getValue())
        .containsExactly(
            "7",
            LocalDateTime.parse("2026-11-30T16:00:00"),
            LocalDateTime.parse("2026-12-01T16:00:00"));
    verify(jdbc)
        .queryForObject(
            "SELECT COUNT(*) FROM application WHERE applicant_id=? AND status='DRAFT'",
            Long.class,
            "7");
    verify(jdbc)
        .queryForObject(
            "SELECT COUNT(*) FROM instance_node n JOIN flow_instance f ON f.id=n.instance_id JOIN application a ON a.id=f.application_id WHERE n.approver_id=? AND n.status='PENDING' AND a.status='IN_REVIEW'",
            Long.class,
            "7");
    verify(jdbc)
        .queryForObject(
            "SELECT COUNT(*) FROM instance_node n JOIN flow_instance f ON f.id=n.instance_id JOIN application a ON a.id=f.application_id WHERE n.approver_id=? AND n.status='PENDING' AND a.status='IN_REVIEW' AND n.due_at<=?",
            Long.class,
            "7",
            LocalDateTime.parse("2026-12-01T00:00:00"));
  }

  @Test
  void departmentRequiresStatisticsNotBodyAndUsesSubmissionDepartment() {
    when(access.hasAbility(actor, "STATISTICS", "2")).thenReturn(true);
    var out = service.get(actor, Map.of("scope", "DEPARTMENT"));
    assertThat(out.get("departmentId")).isEqualTo("2");
    verify(access).hasAbility(actor, "STATISTICS", "2");
    ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
    verify(jdbc).queryForList(sql.capture(), any(Object[].class));
    assertThat(sql.getValue()).contains("a.dept_id=?").doesNotContain("JOIN `user`", "READ_BODY");
  }

  @Test
  void administratorOrBodyPermissionDoesNotGrantStatistics() {
    for (String scope : List.of("DEPARTMENT", "ENTERPRISE"))
      assertThatThrownBy(() -> service.get(actor, Map.of("scope", scope)))
          .isInstanceOf(AuthFailure.class)
          .extracting("status")
          .isEqualTo(403);
  }

  @Test
  void enterpriseOnlyAcceptsCurrentExplicitEnterpriseStatisticsGrant() {
    when(jdbc.queryForObject(
            eq(
                "SELECT COUNT(*) FROM data_grant WHERE user_id=? AND ability='STATISTICS' AND scope='ENTERPRISE' AND revoked_at IS NULL AND valid_from<=? AND valid_until>?"),
            eq(Long.class),
            any(Object[].class)))
        .thenReturn(1L);
    var out = service.get(actor, Map.of("scope", "ENTERPRISE"));
    assertThat(out.get("submittedTotal")).isEqualTo("0");
    assertThat(out.get("approvedAmounts"))
        .isEqualTo(
            Map.of("purchaseExpected", "0.00", "travelBudget", "0.00", "reimbursement", "0.00"));
  }
}
