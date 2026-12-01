package cn.edu.approval.file;

import cn.edu.approval.common.BusinessAccess;
import cn.edu.approval.identity.AuthFailure;
import cn.edu.approval.identity.AuthPrincipal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

/** Same bytes are only a warning, never a finding of fraudulent reimbursement. */
@Service
@Profile("db & !migrate")
public class DuplicateReceiptService {
  private final JdbcTemplate jdbc;
  private final BusinessAccess access;
  private final TransactionTemplate tx;

  public DuplicateReceiptService(
      JdbcTemplate jdbc, BusinessAccess access, PlatformTransactionManager manager) {
    this.jdbc = jdbc;
    this.access = access;
    tx = new TransactionTemplate(manager);
    tx.setReadOnly(true);
    tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
  }

  public Map<String, Object> check(AuthPrincipal actor, String applicationId) {
    if (applicationId == null
        || !applicationId.matches("[1-9][0-9]{0,19}")
        || new BigInteger(applicationId).compareTo(new BigInteger("18446744073709551615")) > 0)
      throw new AuthFailure(400, "INVALID_APPLICATION_INPUT", 0);
    try {
      return tx.execute(
          ignored -> {
            access.requireActive(actor);
            var apps = jdbc.queryForList("SELECT * FROM application WHERE id=?", applicationId);
            if (apps.size() != 1 || !access.canRead(actor, apps.get(0)))
              throw new AuthFailure(404, "APPLICATION_NOT_FOUND", 0);
            if (!"REIMBURSEMENT".equals(apps.get(0).get("type"))) return warning(false, List.of());
            // Other drafts, rejected and withdrawn applications never participate. Purpose is
            // checked
            // on both sides: an ordinary attachment with identical bytes is not a receipt match.
            var matches =
                jdbc.queryForList(
                    "SELECT DISTINCT a.* FROM file_binding own JOIN file_binding other ON other.receipt_sha256=own.receipt_sha256 JOIN application a ON a.id=other.application_id WHERE own.application_id=? AND own.purpose='EXPENSE_RECEIPT' AND other.purpose='EXPENSE_RECEIPT' AND a.id<>? AND a.type='REIMBURSEMENT' AND a.status IN ('IN_REVIEW','APPROVED') ORDER BY a.id",
                    applicationId,
                    applicationId);
            List<Map<String, String>> visible = new ArrayList<>();
            boolean anonymous = false;
            for (var match : matches) {
              if (access.canRead(actor, match))
                visible.add(
                    Map.of(
                        "applicationId",
                        match.get("id").toString(),
                        "applicationNo",
                        match.get("application_no").toString()));
              else anonymous = true;
            }
            return warning(anonymous, visible);
          });
    } catch (DataAccessException | TransactionException ex) {
      throw new AuthFailure(503, "DATABASE_UNAVAILABLE", 0);
    }
  }

  /**
   * Run after a successful write/replay. Never persist permission-dependent links in
   * request_record.
   */
  public Map<String, Object> decorate(AuthPrincipal actor, String id, Map<String, Object> result) {
    Map<String, Object> out = new LinkedHashMap<>(result);
    out.put("receiptWarnings", check(actor, id));
    return out;
  }

  private static Map<String, Object> warning(boolean anonymous, List<Map<String, String>> visible) {
    boolean present = anonymous || !visible.isEmpty();
    return Map.of(
        "hasWarning",
        present,
        "message",
        present ? "其他审批中或已通过报销单存在相同文件；仅为相同字节提示，不代表重复报销，不阻断提交。重拍、裁剪或转换格式无法检测。" : "",
        "matches",
        visible,
        "anonymousWarning",
        anonymous);
  }
}
