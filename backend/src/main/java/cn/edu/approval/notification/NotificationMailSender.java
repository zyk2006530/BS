package cn.edu.approval.notification;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.stereotype.Component;

/** SMTP configuration stays outside business data. No form or applicant content enters mail. */
@Component
@Profile("db & !migrate")
public class NotificationMailSender {
  private final JavaMailSenderImpl sender;
  private final String from;
  private final String entryUrl;

  public NotificationMailSender(
      @Value("${app.mail.host:}") String host,
      @Value("${app.mail.port:587}") int port,
      @Value("${app.mail.username:}") String username,
      @Value("${app.mail.password:}") String password,
      @Value("${app.mail.from:}") String from,
      @Value("${app.mail.starttls:true}") boolean tls,
      @Value("${app.mail.entry-url:http://localhost}") String entryUrl) {
    sender = new JavaMailSenderImpl();
    sender.setHost(host);
    sender.setPort(port);
    sender.setUsername(username);
    sender.setPassword(password);
    var props = sender.getJavaMailProperties();
    props.setProperty("mail.smtp.auth", Boolean.toString(!username.isBlank()));
    props.setProperty("mail.smtp.starttls.enable", Boolean.toString(tls));
    props.setProperty("mail.smtp.starttls.required", Boolean.toString(tls));
    props.setProperty("mail.smtp.connectiontimeout", "10000");
    props.setProperty("mail.smtp.timeout", "10000");
    props.setProperty("mail.smtp.writetimeout", "10000");
    this.from = from;
    this.entryUrl = entryUrl;
    if (!entryUrl.matches("https?://[^\\r\\n]+") || from.contains("\r") || from.contains("\n"))
      throw new IllegalArgumentException("Invalid mail configuration");
  }

  public void send(String recipient, String applicationNo, String status) {
    if (sender.getHost() == null || sender.getHost().isBlank() || from.isBlank())
      throw new IllegalStateException("SMTP unavailable");
    SimpleMailMessage message = new SimpleMailMessage();
    message.setTo(recipient);
    message.setFrom(from);
    message.setSubject("审批状态通知");
    message.setText("编号：" + applicationNo + "\n状态：" + status + "\n办理入口：" + entryUrl);
    sender.send(message);
  }
}
