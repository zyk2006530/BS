package cn.edu.approval.security;

import static org.assertj.core.api.Assertions.assertThat;

import cn.edu.approval.custom.TemplateController;
import cn.edu.approval.workflow.WorkflowController;
import org.junit.jupiter.api.Test;
import org.springframework.core.MethodParameter;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.web.bind.annotation.RestControllerAdvice;

class WorkflowResponseContractTest {
  @Test
  void workflowAndTemplateControllersUseTheStandardSuccessEnvelope() {
    var advice = new IdentityResponses(java.time.Clock.systemUTC());
    var packages = IdentityResponses.class.getAnnotation(RestControllerAdvice.class).basePackages();
    for (Class<?> controller :
        new Class<?>[] {WorkflowController.class, TemplateController.class}) {
      assertThat(packages).contains(controller.getPackageName());
      var method = new MethodParameter(controller.getDeclaredMethods()[0], -1);
      assertThat(advice.supports(method, MappingJackson2HttpMessageConverter.class)).isTrue();
    }
  }
}
