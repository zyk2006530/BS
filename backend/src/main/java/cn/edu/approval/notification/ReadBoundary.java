package cn.edu.approval.notification;

import cn.edu.approval.identity.AuthFailure;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.Base64;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/** Opaque, user-bound read watermark. It deliberately does not contain an inbox revision. */
@Component
@Profile("db & !migrate")
public class ReadBoundary {
  private final byte[] key;
  private final Clock clock;

  public ReadBoundary(@Value("${app.notifications.signing-key:}") String secret, Clock clock) {
    this.clock = clock;
    if (secret.isBlank()) {
      key = new byte[32];
      new java.security.SecureRandom().nextBytes(key);
    } else {
      if (secret.getBytes(StandardCharsets.UTF_8).length < 32)
        throw new IllegalArgumentException(
            "Notification signing key must contain at least 32 bytes");
      key = secret.getBytes(StandardCharsets.UTF_8);
    }
  }

  public String issue(String user, String boundary) {
    String payload = user + ":" + boundary + ":" + clock.instant().getEpochSecond();
    return encode(payload.getBytes(StandardCharsets.UTF_8)) + "." + encode(sign(payload));
  }

  public String verify(String token, String user) {
    try {
      if (token == null || token.length() > 400) throw new IllegalArgumentException();
      String[] parts = token.split("\\.", -1);
      if (parts.length != 2) throw new IllegalArgumentException();
      String payload = new String(Base64.getUrlDecoder().decode(parts[0]), StandardCharsets.UTF_8);
      if (!MessageDigest.isEqual(sign(payload), Base64.getUrlDecoder().decode(parts[1])))
        throw new IllegalArgumentException();
      String[] fields = payload.split(":", -1);
      if (fields.length != 3 || !fields[0].equals(user) || !fields[1].matches("0|[1-9][0-9]{0,19}"))
        throw new IllegalArgumentException();
      if (new BigInteger(fields[1]).compareTo(new BigInteger("18446744073709551615")) > 0)
        throw new IllegalArgumentException();
      long issued = Long.parseLong(fields[2]);
      long now = clock.instant().getEpochSecond();
      if (issued > now || now - issued >= 900) throw new IllegalArgumentException();
      return fields[1];
    } catch (IllegalArgumentException ex) {
      throw new AuthFailure(
          409, "READ_BOUNDARY_EXPIRED", "Refresh notifications and confirm again");
    }
  }

  private byte[] sign(String payload) {
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(key, "HmacSHA256"));
      return mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
    } catch (java.security.GeneralSecurityException ex) {
      throw new IllegalStateException("HMAC unavailable", ex);
    }
  }

  private static String encode(byte[] value) {
    return Base64.getUrlEncoder().withoutPadding().encodeToString(value);
  }
}
