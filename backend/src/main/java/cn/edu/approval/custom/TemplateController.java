package cn.edu.approval.custom;

import cn.edu.approval.identity.AuthPrincipal;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("db & !migrate")
@RequestMapping("/api/v1")
public class TemplateController {
  private final TemplateService service;

  public TemplateController(TemplateService service) {
    this.service = service;
  }

  @GetMapping("/templates")
  Map<String, Object> available(@RequestAttribute("identity") AuthPrincipal p) {
    return service.list(p, false);
  }

  @GetMapping("/templates/{id}/versions/{vid}")
  CustomFormService.VersionDefinition version(
      @RequestAttribute("identity") AuthPrincipal p,
      @PathVariable String id,
      @PathVariable String vid) {
    return service.version(p, id, vid);
  }

  @GetMapping("/admin/templates")
  Map<String, Object> templates(@RequestAttribute("identity") AuthPrincipal p) {
    return service.list(p, true);
  }

  @GetMapping("/admin/templates/{id}")
  Map<String, Object> detail(
      @RequestAttribute("identity") AuthPrincipal p, @PathVariable String id) {
    return service.detail(p, id);
  }

  @PostMapping("/admin/templates")
  @ResponseStatus(HttpStatus.CREATED)
  Map<String, Object> create(
      @RequestAttribute("identity") AuthPrincipal p,
      @RequestBody JsonNode body,
      HttpServletResponse response) {
    return service.create(p, body, response.getHeader("X-Request-Id"));
  }

  @PutMapping("/admin/templates/{id}/draft")
  Map<String, Object> save(
      @RequestAttribute("identity") AuthPrincipal p,
      @PathVariable String id,
      @RequestBody JsonNode body,
      HttpServletResponse response) {
    return service.save(p, id, body, response.getHeader("X-Request-Id"));
  }

  @PostMapping("/admin/templates/{id}/{action:publish|enable|disable}")
  Map<String, Object> action(
      @RequestAttribute("identity") AuthPrincipal p,
      @PathVariable String id,
      @PathVariable String action,
      @RequestBody JsonNode body,
      HttpServletResponse response) {
    return service.action(p, id, action, body, response.getHeader("X-Request-Id"));
  }
}
