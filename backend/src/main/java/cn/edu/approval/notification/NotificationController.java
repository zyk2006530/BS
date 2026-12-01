package cn.edu.approval.notification;

import cn.edu.approval.identity.AuthPrincipal;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("db & !migrate")
@RequestMapping("/api/v1")
public class NotificationController {
  private final NotificationService service;

  public NotificationController(NotificationService service) {
    this.service = service;
  }

  @GetMapping("/notifications")
  public Map<String, Object> list(
      @RequestAttribute("identity") AuthPrincipal actor,
      @RequestParam Map<String, String> filters) {
    return service.list(actor, filters);
  }

  @GetMapping("/notification-sync")
  public Map<String, Object> sync(
      @RequestAttribute("identity") AuthPrincipal actor,
      @RequestParam Map<String, String> filters) {
    return service.sync(actor, filters);
  }

  @PostMapping("/notifications/{id}/read")
  public Map<String, Object> read(
      @RequestAttribute("identity") AuthPrincipal actor,
      @PathVariable String id,
      @RequestBody JsonNode body) {
    return service.read(actor, id, body, false);
  }

  @PostMapping("/notifications/read-all")
  public Map<String, Object> readAll(
      @RequestAttribute("identity") AuthPrincipal actor, @RequestBody JsonNode body) {
    return service.read(actor, null, body, true);
  }

  @GetMapping("/admin/mail-deliveries")
  public Map<String, Object> mail(
      @RequestAttribute("identity") AuthPrincipal actor,
      @RequestParam Map<String, String> filters) {
    return service.mail(actor, filters);
  }
}
