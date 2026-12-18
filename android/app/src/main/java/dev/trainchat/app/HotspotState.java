package dev.trainchat.app;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;

/**
 * Pure state machine of LocalOnlyHotspot attempts (no Android imports).
 *
 * <p>Every start gets a monotonic attempt id. Only the latest open attempt may
 * publish the active access point or clear it; callbacks from older attempts
 * (after timeout, interruption, a permission retry or a superseding start)
 * close their own reservation exactly once and never replace the new network.
 *
 * <p>SSID decoding follows the Kotlin reference ({@code WifiNetwork.ssidOf}):
 * API 31/32 use the legacy {@code SoftApConfiguration.getSsid()} string;
 * API 33+ read the UTF-8 bytes of {@code WifiSsid}. The original spacing of
 * the network name is preserved; only the blank check trims a copy.
 */
final class HotspotState {
    /** Closeable reservation; WifiBridge wraps the Android reservation in a lambda. */
    interface Reservation {
        void close();
    }

    static final class Attempt {
        final long id;
        final CountDownLatch done = new CountDownLatch(1);
        boolean open = true;
        boolean succeeded;
        String error = "";
        Reservation closedCandidate;

        Attempt(long id) {
            this.id = id;
        }
    }

    private long nextId;
    private Attempt current;
    private Reservation reservation;
    private long ownerId;
    private String ssid = "";
    private String passphrase = "";

    /**
     * Decodes the hotspot SSID for the selected API branch.
     * The value is never trimmed here: leading/trailing spaces are part of the
     * network name and must survive the trip into QR credentials.
     */
    static String ssidForApi(boolean tiramisuOrNewer, String legacySsid, byte[] wifiSsidBytes) {
        if (tiramisuOrNewer) {
            return wifiSsidBytes == null ? null : new String(wifiSsidBytes, StandardCharsets.UTF_8);
        }
        return legacySsid;
    }

    static boolean hasText(String value) {
        return value != null && !value.trim().isEmpty();
    }

    synchronized boolean hasActiveHotspot() {
        return reservation != null && !ssid.isEmpty();
    }

    synchronized String ssid() {
        return ssid;
    }

    synchronized String passphrase() {
        return passphrase;
    }

    /** Registers a new attempt unless an active hotspot already exists. */
    synchronized Attempt begin() {
        if (hasActiveHotspot()) {
            return null;
        }
        if (current != null && current.open) {
            current.open = false;
            current.error = "запуск точки доступа заменён новым";
            current.done.countDown();
        }
        nextId++;
        current = new Attempt(nextId);
        return current;
    }

    /**
     * Handles a LocalOnlyHotspot onStarted callback.
     *
     * <p>Missing/blank SSID or passphrase completes the attempt with an error
     * and closes the reservation exactly once. A callback of a stale attempt
     * closes its reservation exactly once and never touches the active state.
     */
    synchronized boolean onStarted(
            Attempt attempt, Reservation candidate, String candidateSsid, String candidatePassphrase) {
        if (attempt == null || attempt != current || !attempt.open) {
            closeOnce(attempt, candidate);
            return false;
        }
        attempt.open = false;
        if (!hasText(candidateSsid) || !hasText(candidatePassphrase)) {
            attempt.error = "точка доступа не сообщила SSID или пароль";
            closeOnce(attempt, candidate);
            attempt.done.countDown();
            return false;
        }
        attempt.succeeded = true;
        reservation = candidate;
        ownerId = attempt.id;
        ssid = candidateSsid;
        passphrase = candidatePassphrase;
        attempt.done.countDown();
        return true;
    }

    /** Handles a failure while reading reservation parameters in onStarted. */
    synchronized void onStartedFailure(Attempt attempt, Reservation candidate, String message) {
        if (attempt == null || attempt != current || !attempt.open) {
            closeOnce(attempt, candidate);
            return;
        }
        attempt.open = false;
        attempt.error = message == null ? "" : message;
        closeOnce(attempt, candidate);
        attempt.done.countDown();
    }

    synchronized void onStopped(Attempt attempt) {
        if (attempt != null && attempt.id == ownerId && reservation != null) {
            // System stopped our active hotspot: clear state without closing again.
            reservation = null;
            ownerId = 0;
            ssid = "";
            passphrase = "";
            return;
        }
        if (attempt != null && attempt == current && attempt.open) {
            attempt.open = false;
            attempt.error = "точка доступа была остановлена системой";
            attempt.done.countDown();
        }
    }

    synchronized void onFailed(Attempt attempt, int reason) {
        if (attempt != null && attempt == current && attempt.open) {
            attempt.open = false;
            attempt.error = "не удалось создать точку доступа (код " + reason + ")";
            attempt.done.countDown();
        }
    }

    /** Fails an open attempt synchronously (exception before any callback). */
    synchronized void fail(Attempt attempt, String message) {
        if (attempt != null && attempt == current && attempt.open) {
            attempt.open = false;
            attempt.error = message == null ? "" : message;
            attempt.done.countDown();
        }
    }

    /**
     * Handles the wait timeout. If onStarted won the race and installed the
     * reservation just as the wait timed out, the reservation is closed once
     * and the attempt is reported as failed. A later callback closes its own
     * reservation in {@link #onStarted}.
     */
    synchronized String timeout(Attempt attempt) {
        if (attempt != null && attempt == current) {
            attempt.open = false;
            if (attempt.succeeded && attempt.id == ownerId) {
                Reservation owned = reservation;
                reservation = null;
                ownerId = 0;
                ssid = "";
                passphrase = "";
                attempt.succeeded = false;
                closeOnce(attempt, owned);
            }
            attempt.done.countDown();
        }
        return "таймаут запуска точки доступа (15 с)";
    }

    /** Handles an interrupted wait the same way as {@link #timeout}. */
    synchronized String interrupt(Attempt attempt) {
        if (attempt != null && attempt == current) {
            attempt.open = false;
            if (attempt.succeeded && attempt.id == ownerId) {
                Reservation owned = reservation;
                reservation = null;
                ownerId = 0;
                ssid = "";
                passphrase = "";
                attempt.succeeded = false;
                closeOnce(attempt, owned);
            }
            attempt.done.countDown();
        }
        return "запуск точки доступа прерван";
    }

    synchronized String errorOf(Attempt attempt) {
        return attempt == null || attempt.error == null ? "" : attempt.error;
    }

    /** Clears the active hotspot (explicit stop) and returns its reservation to close. */
    synchronized Reservation clearActive() {
        Reservation active = reservation;
        reservation = null;
        ownerId = 0;
        ssid = "";
        passphrase = "";
        return active;
    }

    /** Closes a candidate at most once per attempt (duplicate callbacks are ignored). */
    private static void closeOnce(Attempt attempt, Reservation candidate) {
        if (candidate == null) {
            return;
        }
        if (attempt != null) {
            if (attempt.closedCandidate == candidate) {
                return;
            }
            attempt.closedCandidate = candidate;
        }
        close(candidate);
    }

    private static void close(Reservation reservation) {
        if (reservation == null) {
            return;
        }
        try {
            reservation.close();
        } catch (Exception ignored) {
            // Reservation уже освобождена системой.
        }
    }
}
