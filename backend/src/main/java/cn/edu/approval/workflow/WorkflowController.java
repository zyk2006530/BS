package cn.edu.approval.workflow;

import cn.edu.approval.identity.AuthPrincipal;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("db & !migrate")
@RequestMapping("/api/v1")
public class WorkflowController {
  private final WorkflowService service;
  private final WorkflowQueries queries;
  private final WorkflowPolicyService policies;
  private final cn.edu.approval.file.DuplicateReceiptService receipts;

  public WorkflowController(
      WorkflowService service,
      WorkflowQueries queries,
      WorkflowPolicyService policies,
      cn.edu.approval.file.DuplicateReceiptService receipts) {
    this.service = service;
    this.queries = queries;
    this.policies = policies;
    this.receipts = receipts;
  }

  @GetMapping("/applications/{id}/workflow")
  public Map<String, Object> detail(
      @RequestAttribute("identity") AuthPrincipal actor, @PathVariable String id) {
    return receipts.decorate(actor, id, service.detail(actor, id));
  }

  @PostMapping("/applications/{id}/preview-route")
  public Map<String, Object> preview(
      @RequestAttribute("identity") AuthPrincipal actor,
      @PathVariable String id,
      @RequestBody JsonNode body) {
    return service.preview(actor, id, body);
  }

  @PostMapping("/applications/{id}/submit")
  public Map<String, Object> submit(
      @RequestAttribute("identity") AuthPrincipal actor,
      @PathVariable String id,
      @RequestHeader("Idempotency-Key") String key,
      @RequestBody JsonNode body) {
    return receipts.decorate(actor, id, service.submit(actor, id, key, body));
  }

  @PostMapping("/applications/{id}/withdraw")
  public Map<String, Object> withdraw(
      @RequestAttribute("identity") AuthPrincipal actor,
      @PathVariable String id,
      @RequestHeader("Idempotency-Key") String key,
      @RequestBody JsonNode body) {
    return service.act(actor, id, "WITHDRAW", key, body);
  }

  @PostMapping("/tasks/{id}/approve")
  public Map<String, Object> approve(
      @RequestAttribute("identity") AuthPrincipal actor,
      @PathVariable String id,
      @RequestHeader("Idempotency-Key") String key,
      @RequestBody JsonNode body) {
    return service.act(actor, id, "APPROVE", key, body);
  }

  @PostMapping("/tasks/{id}/reject")
  public Map<String, Object> reject(
      @RequestAttribute("identity") AuthPrincipal actor,
      @PathVariable String id,
      @RequestHeader("Idempotency-Key") String key,
      @RequestBody JsonNode body) {
    return service.act(actor, id, "REJECT", key, body);
  }

  @PostMapping("/admin/tasks/{id}/reassign")
  public Map<String, Object> reassign(
      @RequestAttribute("identity") AuthPrincipal actor,
      @PathVariable String id,
      @RequestHeader("Idempotency-Key") String key,
      @RequestBody JsonNode body) {
    return service.reassign(actor, id, key, body);
  }

  @GetMapping("/tasks")
  public Map<String, Object> tasks(
      @RequestAttribute("identity") AuthPrincipal actor,
      @RequestParam Map<String, String> filters) {
    return queries.list(actor, false, filters);
  }

  @GetMapping("/handled")
  public Map<String, Object> handled(
      @RequestAttribute("identity") AuthPrincipal actor,
      @RequestParam Map<String, String> filters) {
    return queries.list(actor, true, filters);
  }

  @GetMapping("/admin/policy-versions")
  public Map<String, Object> policies(@RequestAttribute("identity") AuthPrincipal actor) {
    return policies.list(actor);
  }

  @PostMapping("/admin/policy-versions")
  @ResponseStatus(HttpStatus.CREATED)
  public Map<String, Object> createPolicy(
      @RequestAttribute("identity") AuthPrincipal actor, @RequestBody JsonNode body) {
    return policies.create(actor, body);
  }

  @PostMapping("/admin/policy-versions/{id}/publish")
  public Map<String, Object> publish(
      @RequestAttribute("identity") AuthPrincipal actor,
      @PathVariable String id,
      @RequestBody JsonNode body) {
    return policies.publish(actor, id, body);
  }
}
