package dev.trainchat.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.Test;

/** R02: API-branched SSID decoding and stale LocalOnlyHotspot callback handling. */
public final class HotspotStateTest {
    private static final class FakeReservation implements HotspotState.Reservation {
        int closeCount;

        @Override
        public void close() {
            closeCount++;
        }
    }

    private static byte[] utf8(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    public void api31And32UseLegacySsidString() {
        assertEquals("My Network", HotspotState.ssidForApi(false, "My Network", utf8("ignored")));
        assertEquals("  Movie Night  ", HotspotState.ssidForApi(false, "  Movie Night  ", null));
        assertNull(HotspotState.ssidForApi(false, null, utf8("ignored")));
    }

    @Test
    public void api33PlusReadsWifiSsidBytesAsUtf8AndPreservesSpaces() {
        String unicode = "  Домашняя сеть 🏠  ";
        assertEquals(unicode, HotspotState.ssidForApi(true, "ignored", utf8(unicode)));
        assertNull(HotspotState.ssidForApi(true, "ignored", null));
    }

    @Test
    public void unicodeSsidMatchesDecodedQrAndPassphraseWithoutLogging() {
        // tc2|<ver>|<port>|<psk>|<name>|<ssid>|<pass>|<addr>|<hostKey>
        String ssid = "  Кино Ночь  ";
        String passphrase = "correct horse battery staple";
        String qr = "tc2|1|47632|room-psk|Комната|" + ssid + "|" + passphrase + "|192.168.43.1|host-key";
        String[] fields = qr.split("\\|", -1);
        String decodedSsid = HotspotState.ssidForApi(true, null, utf8(ssid));
        assertEquals(fields[5], decodedSsid);
        assertEquals(fields[6], passphrase);
        assertTrue(HotspotState.hasText(decodedSsid));
    }

    @Test
    public void missingParametersCompleteWaitAndCloseReservationExactlyOnce() throws Exception {
        String[][] cases = {
            {null, "passphrase"},
            {"", "passphrase"},
            {"   ", "passphrase"},
            {"Network", null},
            {"Network", ""},
            {"Network", "   "},
        };
        for (String[] parameters : cases) {
            HotspotState state = new HotspotState();
            HotspotState.Attempt attempt = state.begin();
            FakeReservation reservation = new FakeReservation();
            assertFalse(state.onStarted(attempt, reservation, parameters[0], parameters[1]));
            assertTrue("wait must complete on missing parameters", attempt.done.await(1, TimeUnit.SECONDS));
            assertFalse(attempt.succeeded);
            assertEquals(1, reservation.closeCount);
            assertFalse(state.hasActiveHotspot());
            assertEquals("", state.ssid());
            assertEquals("точка доступа не сообщила SSID или пароль", state.errorOf(attempt));
            // Repeated completion on the same attempt must not close it again.
            assertFalse(state.onStarted(attempt, reservation, parameters[0], parameters[1]));
            assertEquals(1, reservation.closeCount);
        }
    }

    @Test
    public void nullReservationAndConfigurationFailureDoNotLeakOrActivate() throws Exception {
        HotspotState state = new HotspotState();
        HotspotState.Attempt attempt = state.begin();
        assertFalse(state.onStarted(attempt, null, null, null));
        assertTrue(attempt.done.await(1, TimeUnit.SECONDS));
        assertFalse(state.hasActiveHotspot());

        HotspotState.Attempt second = state.begin();
        assertNotNull(second);
        FakeReservation reservation = new FakeReservation();
        state.onStartedFailure(second, reservation, "не удалось прочитать параметры точки доступа: boom");
        assertTrue(second.done.await(1, TimeUnit.SECONDS));
        assertEquals(1, reservation.closeCount);
        assertFalse(second.succeeded);
        assertEquals("не удалось прочитать параметры точки доступа: boom", state.errorOf(second));
    }

    @Test
    public void successfulStartPreservesSpacingAndPassphrase() throws Exception {
        HotspotState state = new HotspotState();
        HotspotState.Attempt attempt = state.begin();
        FakeReservation reservation = new FakeReservation();
        assertTrue(state.onStarted(attempt, reservation, "  Spot Name  ", "pass phrase"));
        assertTrue(attempt.done.await(1, TimeUnit.SECONDS));
        assertTrue(attempt.succeeded);
        assertTrue(state.hasActiveHotspot());
        assertEquals("  Spot Name  ", state.ssid());
        assertEquals("pass phrase", state.passphrase());
        assertEquals(0, reservation.closeCount);
        // A second begin while active returns null (same hotspot reused).
        assertNull(state.begin());
    }

    @Test
    public void callbackAfterTimeoutClosesReservationOnceAndDoesNotActivate() throws Exception {
        HotspotState state = new HotspotState();
        HotspotState.Attempt attempt = state.begin();
        assertEquals("таймаут запуска точки доступа (15 с)", state.timeout(attempt));
        assertTrue(attempt.done.await(1, TimeUnit.SECONDS));

        FakeReservation late = new FakeReservation();
        assertFalse(state.onStarted(attempt, late, "Late Spot", "password"));
        assertEquals(1, late.closeCount);
        assertFalse(state.hasActiveHotspot());
        assertEquals("", state.ssid());
        // A duplicate late callback also closes its own reservation once.
        FakeReservation duplicate = new FakeReservation();
        assertFalse(state.onStarted(attempt, duplicate, "Late Spot", "password"));
        assertEquals(1, duplicate.closeCount);
    }

    @Test
    public void timeoutAfterInstalledSuccessClosesReservationExactlyOnce() throws Exception {
        HotspotState state = new HotspotState();
        HotspotState.Attempt attempt = state.begin();
        FakeReservation reservation = new FakeReservation();
        assertTrue(state.onStarted(attempt, reservation, "Race Spot", "password"));
        // Callback won the race right at the wait boundary: report timeout, close once.
        assertEquals("таймаут запуска точки доступа (15 с)", state.timeout(attempt));
        assertEquals(1, reservation.closeCount);
        assertFalse(state.hasActiveHotspot());
        assertFalse(attempt.succeeded);
        // Another timeout call must not close it again.
        state.timeout(attempt);
        assertEquals(1, reservation.closeCount);
    }

    @Test
    public void retryAfterPermissionGrantedIgnoresStaleCallbacksFromOldAttempt() throws Exception {
        HotspotState state = new HotspotState();
        // Attempt 1: no permission was granted, request was issued, no callback yet.
        HotspotState.Attempt first = state.begin();
        // Permission granted; user retries. Simulate the first attempt being
        // abandoned (timeout/interrupt) before the second start.
        state.timeout(first);

        // Attempt 2 starts and succeeds.
        HotspotState.Attempt second = state.begin();
        assertNotNull(second);
        FakeReservation newReservation = new FakeReservation();
        assertTrue(state.onStarted(second, newReservation, "New Network", "new pass"));
        assertTrue(state.hasActiveHotspot());
        assertEquals("New Network", state.ssid());

        // The old callback arrives late: it must not replace the new network.
        FakeReservation staleReservation = new FakeReservation();
        assertFalse(state.onStarted(first, staleReservation, "Old Network", "old pass"));
        assertEquals(1, staleReservation.closeCount);
        assertEquals("New Network", state.ssid());
        assertEquals("new pass", state.passphrase());
        assertEquals(0, newReservation.closeCount);
        assertTrue(state.hasActiveHotspot());

        // Stale onStopped/onFailed from the old attempt must not clear or fail the new one.
        state.onStopped(first);
        state.onFailed(first, 1);
        assertTrue(state.hasActiveHotspot());
        assertEquals("New Network", state.ssid());
        assertEquals(0, newReservation.closeCount);
    }

    @Test
    public void supersededAttemptCannotInstallItsReservation() throws Exception {
        HotspotState state = new HotspotState();
        HotspotState.Attempt first = state.begin();
        HotspotState.Attempt second = state.begin();
        assertNotNull(second);
        assertTrue(first.done.await(1, TimeUnit.SECONDS));
        assertEquals("запуск точки доступа заменён новым", state.errorOf(first));

        FakeReservation stale = new FakeReservation();
        assertFalse(state.onStarted(first, stale, "Old", "pass"));
        assertEquals(1, stale.closeCount);
        assertFalse(state.hasActiveHotspot());

        FakeReservation fresh = new FakeReservation();
        assertTrue(state.onStarted(second, fresh, "Fresh", "pass"));
        assertEquals("Fresh", state.ssid());
        assertEquals(0, fresh.closeCount);
    }

    @Test
    public void staleOnStoppedDoesNotClearActiveNewHotspot() throws Exception {
        HotspotState state = new HotspotState();
        HotspotState.Attempt first = state.begin();
        state.fail(first, "нет разрешения");
        HotspotState.Attempt second = state.begin();
        FakeReservation active = new FakeReservation();
        assertTrue(state.onStarted(second, active, "Active", "pass"));

        state.onStopped(first);
        assertTrue(state.hasActiveHotspot());
        assertEquals("Active", state.ssid());

        // Own onStopped clears without closing (system already closed it).
        state.onStopped(second);
        assertFalse(state.hasActiveHotspot());
        assertEquals("", state.ssid());
        assertEquals("", state.passphrase());
        assertEquals(0, active.closeCount);
    }

    @Test
    public void duplicateOnStartedClosesSecondReservationAndKeepsFirst() throws Exception {
        HotspotState state = new HotspotState();
        HotspotState.Attempt attempt = state.begin();
        FakeReservation first = new FakeReservation();
        FakeReservation second = new FakeReservation();
        assertTrue(state.onStarted(attempt, first, "One", "pass"));
        assertFalse(state.onStarted(attempt, second, "Two", "pass"));
        assertEquals(1, second.closeCount);
        assertEquals(0, first.closeCount);
        assertEquals("One", state.ssid());
    }

    @Test
    public void explicitStopClearsAndReturnsActiveReservation() throws Exception {
        HotspotState state = new HotspotState();
        HotspotState.Attempt attempt = state.begin();
        FakeReservation reservation = new FakeReservation();
        assertTrue(state.onStarted(attempt, reservation, "Spot", "pass"));
        HotspotState.Reservation active = state.clearActive();
        assertSame(reservation, active);
        assertFalse(state.hasActiveHotspot());
        assertEquals("", state.ssid());
        // Stopping again returns null and does not double close.
        assertNull(state.clearActive());
        active.close();
        assertEquals(1, reservation.closeCount);
    }

    @Test
    public void onFailedAndInterruptCompleteTheWait() throws Exception {
        HotspotState state = new HotspotState();
        HotspotState.Attempt failed = state.begin();
        state.onFailed(failed, 3);
        assertTrue(failed.done.await(1, TimeUnit.SECONDS));
        assertFalse(failed.succeeded);
        assertEquals("не удалось создать точку доступа (код 3)", state.errorOf(failed));

        HotspotState.Attempt interrupted = state.begin();
        assertEquals("запуск точки доступа прерван", state.interrupt(interrupted));
        assertTrue(interrupted.done.await(1, TimeUnit.SECONDS));
        assertFalse(interrupted.succeeded);
    }

    @Test
    public void repeatedStaleCallbacksEachCloseTheirOwnReservationOnce() {
        HotspotState state = new HotspotState();
        HotspotState.Attempt attempt = state.begin();
        state.timeout(attempt);
        List<FakeReservation> garbage = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            FakeReservation reservation = new FakeReservation();
            garbage.add(reservation);
            assertFalse(state.onStarted(attempt, reservation, "Late " + i, "pass"));
            assertEquals(1, reservation.closeCount);
        }
        assertEquals(3, garbage.size());
    }
}
