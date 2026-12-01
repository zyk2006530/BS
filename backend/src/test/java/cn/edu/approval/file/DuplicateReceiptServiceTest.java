package cn.edu.approval.file;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cn.edu.approval.common.BusinessAccess;
import cn.edu.approval.identity.AuthFailure;
import cn.edu.approval.identity.AuthPrincipal;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;

class DuplicateReceiptServiceTest {
  private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
  private final BusinessAccess access = mock(BusinessAccess.class);
  private final PlatformTransactionManager manager = mock(PlatformTransactionManager.class);
  private final AuthPrincipal actor = new AuthPrincipal("7", "9", "ACTIVE", false, "MINI_PROGRAM");
  private final Map<String, Object> own =
      Map.of(
          "id",
          "9007199254740993",
          "type",
          "REIMBURSEMENT",
          "status",
          "DRAFT",
          "applicant_id",
          "7");
  private final Map<String, Object> hidden =
      Map.of(
          "id",
          "8",
          "application_no",
          "BX-HIDDEN",
          "applicant_name_snapshot",
          "秘密姓名",
          "amount",
          "8888.88",
          "status",
          "APPROVED");
  private final Map<String, Object> visible =
      Map.of("id", "9", "application_no", "BX-VISIBLE", "amount", "9999.99", "status", "IN_REVIEW");
  private DuplicateReceiptService service;

  @BeforeEach
  void setup() {
    when(manager.getTransaction(any(TransactionDefinition.class)))
        .thenReturn(mock(TransactionStatus.class));
    when(jdbc.queryForList(eq("SELECT * FROM application WHERE id=?"), any(Object[].class)))
        .thenReturn(List.of(own));
    when(access.canRead(actor, own)).thenReturn(true);
    service = new DuplicateReceiptService(jdbc, access, manager);
  }

  @Test
  void hiddenCollisionsOnlyProduceOneAnonymousFlagWithoutAnyMetadataOrCount() {
    when(jdbc.queryForList(
            org.mockito.ArgumentMatchers.startsWith("SELECT DISTINCT"), any(Object[].class)))
        .thenReturn(List.of(hidden));
    var warning = service.check(actor, "9007199254740993");
    assertThat(warning)
        .containsEntry("hasWarning", true)
        .containsEntry("anonymousWarning", true)
        .containsEntry("matches", List.of());
    assertThat(warning.toString())
        .doesNotContain("BX-HIDDEN", "秘密姓名", "8888.88", "applicationId=8", "count=");
    assertThat(warning.get("message").toString()).contains("不阻断", "重拍");
    verify(jdbc, never()).update(anyString(), any(Object[].class));
  }

  @Test
  void readableMatchesExposeOnlyLinkIdentifiersAndUnknownMatchesStayAnonymous() {
    when(jdbc.queryForList(
            org.mockito.ArgumentMatchers.startsWith("SELECT DISTINCT"), any(Object[].class)))
        .thenReturn(List.of(hidden, visible));
    when(access.canRead(actor, visible)).thenReturn(true);
    var warning = service.check(actor, "9007199254740993");
    assertThat(warning.get("matches"))
        .isEqualTo(List.of(Map.of("applicationId", "9", "applicationNo", "BX-VISIBLE")));
    assertThat(warning.get("anonymousWarning")).isEqualTo(true);
    assertThat(warning.toString()).doesNotContain("9999.99", "8888.88", "秘密姓名");
  }

  @Test
  void queryExcludesOwnDraftRejectedWithdrawnAndNonReceiptFilesWithoutComparingNumbers() {
    service.check(actor, "9007199254740993");
    ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
    ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
    verify(jdbc, org.mockito.Mockito.times(2)).queryForList(sql.capture(), args.capture());
    assertThat(sql.getAllValues().get(1))
        .contains(
            "own.purpose='EXPENSE_RECEIPT'",
            "other.purpose='EXPENSE_RECEIPT'",
            "other.receipt_sha256=own.receipt_sha256",
            "a.id<>?",
            "a.type='REIMBURSEMENT'",
            "a.status IN ('IN_REVIEW','APPROVED')")
        .doesNotContain("receipt_number", "FOR UPDATE");
    assertThat(args.getAllValues().get(1)).containsExactly("9007199254740993", "9007199254740993");
  }

  @Test
  void noBodyPermissionToSubjectIsIndistinguishableFromMissing() {
    when(access.canRead(actor, own)).thenReturn(false);
    assertThatThrownBy(() -> service.check(actor, "9007199254740993"))
        .isInstanceOf(AuthFailure.class)
        .extracting("status")
        .isEqualTo(404);
    verify(jdbc, never())
        .queryForList(
            org.mockito.ArgumentMatchers.startsWith("SELECT DISTINCT"), any(Object[].class));
  }

  @Test
  void nonReimbursementsDoNotSearchOtherApplications() {
    var purchase = Map.<String, Object>of("id", "1", "type", "PURCHASE");
    when(jdbc.queryForList(eq("SELECT * FROM application WHERE id=?"), any(Object[].class)))
        .thenReturn(List.of(purchase));
    when(access.canRead(actor, purchase)).thenReturn(true);
    assertThat(service.check(actor, "1")).containsEntry("hasWarning", false);
    verify(jdbc, never())
        .queryForList(
            org.mockito.ArgumentMatchers.startsWith("SELECT DISTINCT"), any(Object[].class));
  }

  @Test
  void replayDecorationRechecksCurrentPermissionAndNeverMutatesStoredSuccess() {
    when(jdbc.queryForList(
            org.mockito.ArgumentMatchers.startsWith("SELECT DISTINCT"), any(Object[].class)))
        .thenReturn(List.of(visible));
    when(access.canRead(actor, visible)).thenReturn(true, false);
    Map<String, Object> saved = Map.of("rowVersion", "2");
    var first = service.decorate(actor, "9007199254740993", saved);
    var second = service.decorate(actor, "9007199254740993", saved);
    assertThat(first.toString()).contains("BX-VISIBLE");
    assertThat(second.toString()).doesNotContain("BX-VISIBLE");
    assertThat(saved).containsOnlyKeys("rowVersion");
    verify(jdbc, never()).update(anyString(), any(Object[].class));
  }

  @Test
  void invalidUnsignedIdentifiersCannotReachDatabase() {
    for (String bad : List.of("0", "01", "18446744073709551616", "1e3"))
      assertThatThrownBy(() -> service.check(actor, bad))
          .isInstanceOf(AuthFailure.class)
          .extracting("status")
          .isEqualTo(400);
    org.mockito.Mockito.verifyNoInteractions(jdbc, access);
  }
}
