package cn.edu.approval.workflow;

import static cn.edu.approval.workflow.WorkflowInput.conflict;
import static cn.edu.approval.workflow.WorkflowInput.invalid;
import static cn.edu.approval.workflow.WorkflowInput.text;
import static cn.edu.approval.workflow.WorkflowInput.unavailable;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Component;

@Component
@Profile("db & !migrate")
public class WorkflowBodies {
  private final JdbcTemplate jdbc;

  public WorkflowBodies(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  public Map<String, String> persist(String app, String type, String template, JsonNode snapshot) {
    JsonNode p = snapshot.path("payload");
    Map<String, String> ids = new LinkedHashMap<>();
    switch (type) {
      case "PURCHASE" -> {
        jdbc.update(
            "INSERT INTO purchase(application_id,body) VALUES (?,CAST(? AS JSON))",
            app,
            p.toString());
        int line = 0;
        for (JsonNode row : p.path("items")) {
          BigDecimal quantity = new BigDecimal(text(row, "quantity"));
          BigDecimal price = new BigDecimal(text(row, "unitPrice"));
          String item =
              insert(
                  "INSERT INTO purchase_item(application_id,line_no,client_key,body,quantity,unit_price,line_total) VALUES (?,?,?,CAST(? AS JSON),?,?,?)",
                  app,
                  ++line,
                  text(row, "clientKey"),
                  row.toString(),
                  quantity,
                  price,
                  quantity.multiply(price).setScale(2, RoundingMode.HALF_UP));
          ids.put("item:" + text(row, "clientKey"), item);
        }
        line = 0;
        String selected = null;
        for (JsonNode row : p.path("quotes")) {
          String quote =
              insert(
                  "INSERT INTO supplier_quote(application_id,line_no,client_key,body,total) VALUES (?,?,?,CAST(? AS JSON),?)",
                  app,
                  ++line,
                  text(row, "clientKey"),
                  row.toString(),
                  text(row, "total"));
          ids.put("quote:" + text(row, "clientKey"), quote);
          if (text(row, "clientKey").equals(text(p, "selectedQuoteKey"))) selected = quote;
          jdbc.update(
              "UPDATE file_binding SET quote_id=?,draft_target_key=NULL WHERE application_id=? AND purpose='QUOTE_EVIDENCE' AND draft_target_key=?",
              quote,
              app,
              text(row, "clientKey"));
        }
        if (selected == null) throw conflict();
        jdbc.update(
            "UPDATE purchase SET selected_quote_id=? WHERE application_id=?", selected, app);
      }
      case "TRAVEL" ->
          jdbc.update(
              "INSERT INTO travel(application_id,body,natural_days) VALUES (?,CAST(? AS JSON),?)",
              app,
              p.toString(),
              snapshot.path("naturalDays").longValue());
      case "REIMBURSEMENT" -> {
        jdbc.update(
            "INSERT INTO reimbursement(application_id,body,related_application_id) VALUES (?,CAST(? AS JSON),?)",
            app,
            p.toString(),
            p.path("relatedApplicationId").asText("").isBlank()
                ? null
                : p.path("relatedApplicationId").textValue());
        int line = 0;
        for (JsonNode row : p.path("items")) {
          String item =
              insert(
                  "INSERT INTO expense_item(application_id,line_no,client_key,body,amount,expense_date,type) VALUES (?,?,?,CAST(? AS JSON),?,?,?)",
                  app,
                  ++line,
                  text(row, "clientKey"),
                  row.toString(),
                  text(row, "amount"),
                  text(row, "expenseDate"),
                  text(row, "type"));
          ids.put("expense:" + text(row, "clientKey"), item);
          jdbc.update(
              "UPDATE file_binding SET expense_item_id=?,draft_target_key=NULL WHERE application_id=? AND purpose='EXPENSE_RECEIPT' AND draft_target_key=?",
              item,
              app,
              text(row, "clientKey"));
        }
      }
      case "CUSTOM" ->
          jdbc.update(
              "INSERT INTO custom_form(application_id,template_version_id,form_values) VALUES (?,?,CAST(? AS JSON))",
              app,
              template,
              p.path("formValues").toString());
      default -> throw invalid();
    }
    Long remaining =
        jdbc.queryForObject(
            "SELECT COUNT(*) FROM file_binding WHERE application_id=? AND draft_target_key IS NOT NULL",
            Long.class,
            app);
    if (remaining == null || remaining != 0) throw conflict();
    return ids;
  }

  public String insert(String sql, Object... args) {
    GeneratedKeyHolder holder = new GeneratedKeyHolder();
    jdbc.update(
        connection -> {
          var statement = connection.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS);
          for (int i = 0; i < args.length; i++) statement.setObject(i + 1, args[i]);
          return statement;
        },
        holder);
    if (holder.getKey() == null) throw unavailable();
    return holder.getKey().toString();
  }
}
