package cn.edu.approval.security;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import cn.edu.approval.application.ApplicationController;
import cn.edu.approval.application.ApplicationService;
import cn.edu.approval.file.DuplicateReceiptService;
import cn.edu.approval.identity.AuthPrincipal;
import cn.edu.approval.identity.AuthService;
import cn.edu.approval.notification.NotificationController;
import cn.edu.approval.notification.NotificationService;
import cn.edu.approval.statistics.StatisticsController;
import cn.edu.approval.statistics.StatisticsService;
import cn.edu.approval.workflow.WorkflowController;
import cn.edu.approval.workflow.WorkflowPolicyService;
import cn.edu.approval.workflow.WorkflowQueries;
import cn.edu.approval.workflow.WorkflowService;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Exercises actual endpoint mappings and the real filter/security chain, not only route predicates.
 */
@WebMvcTest(
    controllers = {
      IdentityController.class,
      StatisticsController.class,
      NotificationController.class,
      ApplicationController.class,
      WorkflowController.class
    },
    properties = {
      "APP_CSRF_SECRET=only-for-isolated-tests-32-byte-secret",
      "APP_WEB_ORIGIN=https://approval.example"
    })
@Import({IdentitySecurityConfiguration.class, IdentityErrors.class, IdentityResponses.class})
@ActiveProfiles("db")
class NotificationStatisticsHttpTest {
  private static final String TOKEN = "A".repeat(43);
  private static final String ORIGIN = "https://approval.example";
  private static final AuthPrincipal NATIVE =
      new AuthPrincipal("7", "9", "ACTIVE", false, "MINI_PROGRAM");
  private static final AuthPrincipal WEB = new AuthPrincipal("7", "10", "ACTIVE", false, "WEB");
  private static final List<String> READS =
      List.of(
          "/api/v1/statistics",
          "/api/v1/notification-sync",
          "/api/v1/notifications",
          "/api/v1/applications/1/receipt-warnings",
          "/api/v1/applications/1/workflow");
  private static final List<String> WRITES =
      List.of("/api/v1/notifications/1/read", "/api/v1/notifications/read-all");
  private static final Map<String, Object> RESULT = Map.of("ok", true);
  @Autowired private MockMvc mvc;
  @Autowired private ObjectMapper mapper;
  @MockitoBean private AuthService auth;
  @MockitoBean private StatisticsService statistics;
  @MockitoBean private NotificationService notifications;
  @MockitoBean private ApplicationService applications;
  @MockitoBean private DuplicateReceiptService receipts;
  @MockitoBean private WorkflowService workflow;
  @MockitoBean private WorkflowQueries queries;
  @MockitoBean private WorkflowPolicyService policies;

  @Test
  void everyNewReadRouteRejectsAnonymousInactiveAndForcedPasswordAccounts() throws Exception {
    for (String path : READS) {
      mvc.perform(get(path))
          .andExpect(status().isUnauthorized())
          .andExpect(jsonPath("code").value("UNAUTHENTICATED"));
      for (String inactive : List.of("PENDING", "DISABLED")) {
        when(auth.authenticate(TOKEN, "MINI_PROGRAM"))
            .thenReturn(new AuthPrincipal("7", "9", inactive, false, "MINI_PROGRAM"));
        mvc.perform(get(path).header("Authorization", "Bearer " + TOKEN))
            .andExpect(status().isForbidden())
            .andExpect(jsonPath("code").value("ACCOUNT_NOT_ACTIVE"));
      }
      when(auth.authenticate(TOKEN, "MINI_PROGRAM"))
          .thenReturn(new AuthPrincipal("7", "9", "ACTIVE", true, "MINI_PROGRAM"));
      mvc.perform(get(path).header("Authorization", "Bearer " + TOKEN))
          .andExpect(status().isForbidden())
          .andExpect(jsonPath("code").value("PASSWORD_CHANGE_REQUIRED"));
    }
    verifyNoInteractions(
        statistics, notifications, applications, receipts, workflow, queries, policies);
  }

  @Test
  void activeBearerReachesEveryActualControllerWithRequestLocalIdentityAndEnvelope()
      throws Exception {
    when(auth.authenticate(TOKEN, "MINI_PROGRAM")).thenReturn(NATIVE);
    when(statistics.get(NATIVE, Map.of())).thenReturn(RESULT);
    when(notifications.sync(NATIVE, Map.of())).thenReturn(RESULT);
    when(notifications.list(NATIVE, Map.of())).thenReturn(RESULT);
    when(receipts.check(NATIVE, "1")).thenReturn(RESULT);
    when(workflow.detail(NATIVE, "1")).thenReturn(Map.of("rowVersion", "2"));
    when(receipts.decorate(NATIVE, "1", Map.of("rowVersion", "2"))).thenReturn(RESULT);
    for (String path : READS)
      mvc.perform(get(path).header("Authorization", "Bearer " + TOKEN))
          .andExpect(status().isOk())
          .andExpect(jsonPath("data.ok").value(true))
          .andExpect(jsonPath("requestId").isString())
          .andExpect(jsonPath("serverTime").isString());
    verify(auth, times(READS.size())).authenticate(TOKEN, "MINI_PROGRAM");
    verify(statistics).get(NATIVE, Map.of());
    verify(notifications).sync(NATIVE, Map.of());
    verify(notifications).list(NATIVE, Map.of());
    verify(receipts).check(NATIVE, "1");
    verify(workflow).detail(NATIVE, "1");
    verify(receipts).decorate(NATIVE, "1", Map.of("rowVersion", "2"));
  }

  @Test
  void notificationWritesRejectRestrictedBearerAccountsBeforeService() throws Exception {
    for (String path : WRITES) {
      for (AuthPrincipal restricted :
          List.of(
              new AuthPrincipal("7", "9", "PENDING", false, "MINI_PROGRAM"),
              new AuthPrincipal("7", "9", "ACTIVE", true, "MINI_PROGRAM"))) {
        when(auth.authenticate(TOKEN, "MINI_PROGRAM")).thenReturn(restricted);
        mvc.perform(
                post(path)
                    .header("Authorization", "Bearer " + TOKEN)
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("{}"))
            .andExpect(status().isForbidden())
            .andExpect(
                jsonPath("code")
                    .value(
                        restricted.mustChangePassword()
                            ? "PASSWORD_CHANGE_REQUIRED"
                            : "ACCOUNT_NOT_ACTIVE"));
      }
    }
    verifyNoInteractions(notifications);
  }

  @Test
  void anonymousNotificationWritesWithValidCsrfStillRequireAuthentication() throws Exception {
    var context =
        mvc.perform(get("/api/v1/auth/csrf")).andExpect(status().isOk()).andReturn().getResponse();
    String proof =
        mapper.readTree(context.getContentAsString()).path("data").path("csrfToken").asText();
    for (String path : WRITES)
      mvc.perform(
              post(path)
                  .cookie(context.getCookie("csrf_ctx"))
                  .header("Origin", ORIGIN)
                  .header("X-CSRF-Token", proof)
                  .contentType(MediaType.APPLICATION_JSON)
                  .content("{}"))
          .andExpect(status().isUnauthorized())
          .andExpect(jsonPath("code").value("UNAUTHENTICATED"));
    verifyNoInteractions(auth, notifications);
  }

  @Test
  void activeNativeNotificationWritesUseBearerWithoutWebCsrf() throws Exception {
    when(auth.authenticate(TOKEN, "MINI_PROGRAM")).thenReturn(NATIVE);
    when(notifications.read(eq(NATIVE), any(), any(), anyBoolean())).thenReturn(RESULT);
    for (String path : WRITES)
      mvc.perform(
              post(path)
                  .header("Authorization", "Bearer " + TOKEN)
                  .contentType(MediaType.APPLICATION_JSON)
                  .content("{}"))
          .andExpect(status().isOk())
          .andExpect(jsonPath("data.ok").value(true));
    verify(notifications, times(2)).read(eq(NATIVE), any(), any(), anyBoolean());
  }

  @Test
  void webNotificationWritesRequireOriginAndSessionBoundProofAndAcceptValidProof()
      throws Exception {
    when(auth.authenticate(TOKEN, "WEB")).thenReturn(WEB);
    var context =
        mvc.perform(get("/api/v1/auth/csrf").cookie(new Cookie("sid", TOKEN)))
            .andExpect(status().isOk())
            .andReturn()
            .getResponse();
    Cookie csrf = context.getCookie("csrf_ctx");
    String proof =
        mapper.readTree(context.getContentAsString()).path("data").path("csrfToken").asText();
    for (String path : WRITES) {
      mvc.perform(
              post(path)
                  .cookie(new Cookie("sid", TOKEN))
                  .contentType(MediaType.APPLICATION_JSON)
                  .content("{}"))
          .andExpect(status().isForbidden());
      mvc.perform(
              post(path)
                  .cookie(new Cookie("sid", TOKEN), csrf)
                  .header("Origin", "https://evil.example")
                  .header("X-CSRF-Token", proof)
                  .contentType(MediaType.APPLICATION_JSON)
                  .content("{}"))
          .andExpect(status().isForbidden());
      mvc.perform(
              post(path)
                  .cookie(new Cookie("sid", TOKEN), csrf)
                  .header("Origin", ORIGIN)
                  .header("X-CSRF-Token", "fake")
                  .contentType(MediaType.APPLICATION_JSON)
                  .content("{}"))
          .andExpect(status().isForbidden());
      mvc.perform(
              post(path)
                  .cookie(new Cookie("sid", "B".repeat(43)), csrf)
                  .header("Origin", ORIGIN)
                  .header("X-CSRF-Token", proof)
                  .contentType(MediaType.APPLICATION_JSON)
                  .content("{}"))
          .andExpect(status().isForbidden());
    }
    verifyNoInteractions(notifications);
    when(notifications.read(eq(WEB), any(), any(), anyBoolean())).thenReturn(RESULT);
    for (String path : WRITES)
      mvc.perform(
              post(path)
                  .cookie(new Cookie("sid", TOKEN), csrf)
                  .header("Origin", ORIGIN)
                  .header("X-CSRF-Token", proof)
                  .contentType(MediaType.APPLICATION_JSON)
                  .content("{}"))
          .andExpect(status().isOk())
          .andExpect(jsonPath("data.ok").value(true));
    verify(notifications, times(2)).read(eq(WEB), any(), any(), anyBoolean());
  }
}
