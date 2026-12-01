package cn.edu.approval.statistics;

import cn.edu.approval.identity.AuthPrincipal;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Profile("db & !migrate")
public class StatisticsController {
  private final StatisticsService service;

  public StatisticsController(StatisticsService service) {
    this.service = service;
  }

  @GetMapping("/api/v1/statistics")
  public Map<String, Object> get(
      @RequestAttribute("identity") AuthPrincipal actor,
      @RequestParam org.springframework.util.MultiValueMap<String, String> filters) {
    if (filters.values().stream().anyMatch(values -> values.size() != 1))
      throw new cn.edu.approval.identity.AuthFailure(400, "INVALID_STATISTICS_INPUT", 0);
    return service.get(actor, filters.toSingleValueMap());
  }
}
