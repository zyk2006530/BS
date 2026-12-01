package cn.edu.approval.notification;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import cn.edu.approval.identity.AuthFailure;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ReadBoundaryTest {
  private final Instant now = Instant.parse("2026-12-01T00:00:00Z");

  private ReadBoundary signer(Instant time) {
    return new ReadBoundary(
        "test-signing-secret-with-at-least-32-bytes", Clock.fixed(time, ZoneOffset.UTC));
  }

  @Test
  void userAndBoundaryAreSignedAndRepeatableWithoutRevision() {
    String token = signer(now).issue("9007199254740993", "18446744073709551615");
    assertEquals(
        "18446744073709551615", signer(now.plusSeconds(899)).verify(token, "9007199254740993"));
    assertEquals("18446744073709551615", signer(now).verify(token, "9007199254740993"));
    assertThrows(AuthFailure.class, () -> signer(now).verify(token, "2"));
    assertThrows(AuthFailure.class, () -> signer(now).verify(token + "x", "9007199254740993"));
  }

  @Test
  void exactFifteenMinuteBoundaryAndFutureTokenRequireRefresh() {
    String token = signer(now).issue("1", "3");
    assertEquals(
        409,
        assertThrows(AuthFailure.class, () -> signer(now.plusSeconds(900)).verify(token, "1"))
            .status());
    assertThrows(AuthFailure.class, () -> signer(now.minusSeconds(1)).verify(token, "1"));
    assertThrows(AuthFailure.class, () -> signer(now).verify(null, "1"));
  }

  @Test
  void taskDigestIsNumericallySortedAndChangesForSameCountReplacementOrVersions() {
    var first = Map.<String, Object>of("id", "10", "assignment_version", "1", "row_version", "2");
    var second = Map.<String, Object>of("id", "2", "assignment_version", "1", "row_version", "2");
    String digest = NotificationService.taskDigest(List.of(first, second));
    assertEquals(digest, NotificationService.taskDigest(List.of(second, first)));
    assertNotEquals(
        digest,
        NotificationService.taskDigest(
            List.of(first, Map.of("id", "3", "assignment_version", "1", "row_version", "2"))));
    assertNotEquals(
        NotificationService.taskDigest(List.of(first)),
        NotificationService.taskDigest(
            List.of(Map.of("id", "10", "assignment_version", "2", "row_version", "2"))));
    assertNotEquals(
        NotificationService.taskDigest(List.of(first)),
        NotificationService.taskDigest(
            List.of(Map.of("id", "10", "assignment_version", "1", "row_version", "3"))));
  }

  @Test
  void retriesAreOneFiveThirtyMinutesWithBoundedTail() {
    assertEquals(1, NotificationMaintenance.retryMinutes(1));
    assertEquals(5, NotificationMaintenance.retryMinutes(2));
    assertEquals(30, NotificationMaintenance.retryMinutes(3));
    assertEquals(30, NotificationMaintenance.retryMinutes(1000));
  }
}
