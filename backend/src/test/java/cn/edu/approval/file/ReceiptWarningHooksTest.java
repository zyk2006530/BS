package cn.edu.approval.file;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import cn.edu.approval.application.ApplicationController;
import cn.edu.approval.application.ApplicationService;
import cn.edu.approval.identity.AuthPrincipal;
import cn.edu.approval.workflow.WorkflowController;
import cn.edu.approval.workflow.WorkflowPolicyService;
import cn.edu.approval.workflow.WorkflowQueries;
import cn.edu.approval.workflow.WorkflowService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ReceiptWarningHooksTest {
  private final AuthPrincipal actor = new AuthPrincipal("7", "9", "ACTIVE", false, "MINI_PROGRAM");
  private final DuplicateReceiptService receipts = mock(DuplicateReceiptService.class);
  private final Map<String, Object> saved = Map.of("rowVersion", "2");
  private final Map<String, Object> decorated =
      Map.of("rowVersion", "2", "receiptWarnings", Map.of("hasWarning", true));

  @Test
  void selectionBindingChecksAfterSuccessSoWarningDoesNotBlockBinding() throws Exception {
    var files = mock(FileService.class);
    var body = new ObjectMapper().readTree("{}");
    when(files.bind(actor, "1", "key", body)).thenReturn(saved);
    when(receipts.decorate(actor, "1", saved)).thenReturn(decorated);
    var controller = new FileController(files, mock(PrivateFileStore.class), receipts);
    assertThat(controller.bind(actor, "1", "key", body)).isSameAs(decorated);
    var order = inOrder(files, receipts);
    order.verify(files).bind(actor, "1", "key", body);
    order.verify(receipts).decorate(actor, "1", saved);
  }

  @Test
  void submitAndReplayCheckAfterBusinessResultWithoutChangingExecution() throws Exception {
    var workflow = mock(WorkflowService.class);
    var body = new ObjectMapper().readTree("{}");
    when(workflow.submit(actor, "1", "key", body)).thenReturn(saved);
    when(receipts.decorate(actor, "1", saved)).thenReturn(decorated);
    var controller =
        new WorkflowController(
            workflow, mock(WorkflowQueries.class), mock(WorkflowPolicyService.class), receipts);
    assertThat(controller.submit(actor, "1", "key", body)).isSameAs(decorated);
    var order = inOrder(workflow, receipts);
    order.verify(workflow).submit(actor, "1", "key", body);
    order.verify(receipts).decorate(actor, "1", saved);
  }

  @Test
  void workflowDetailChecksCurrentPermissionsThenDecoratesWithFreshReceiptWarnings() {
    var workflow = mock(WorkflowService.class);
    when(workflow.detail(actor, "1")).thenReturn(saved);
    when(receipts.decorate(actor, "1", saved)).thenReturn(decorated);
    var controller =
        new WorkflowController(
            workflow, mock(WorkflowQueries.class), mock(WorkflowPolicyService.class), receipts);
    assertThat(controller.detail(actor, "1")).isSameAs(decorated);
    var order = inOrder(workflow, receipts);
    order.verify(workflow).detail(actor, "1");
    order.verify(receipts).decorate(actor, "1", saved);
  }

  @Test
  void financeDetailAlwaysChecksCurrentCollisionAndReadPermission() {
    var applications = mock(ApplicationService.class);
    when(applications.get(actor, "1")).thenReturn(saved);
    when(receipts.decorate(actor, "1", saved)).thenReturn(decorated);
    var controller = new ApplicationController(applications, receipts);
    assertThat(controller.detail(actor, "1")).isSameAs(decorated);
    var order = inOrder(applications, receipts);
    order.verify(applications).get(actor, "1");
    order.verify(receipts).decorate(actor, "1", saved);
  }
}
