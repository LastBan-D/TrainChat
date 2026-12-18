package dev.trainchat.app;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

/** R19: pure-JVM checks for the MediaStore wire response state machine. */
public class MediaScanEngineTest {
    private static final String ERROR = MediaScanEngine.error(MediaScanEngine.COLLECTION_ERROR);

    private static final class ScriptedCursor implements MediaScanEngine.RowCursor {
        private final Deque<String[]> rows;
        private final RuntimeException failure;
        private final boolean failAfterRows;
        boolean closed;

        private ScriptedCursor(
                String[][] rows, RuntimeException failure, boolean failAfterRows) {
            this.rows = new ArrayDeque<>(Arrays.asList(rows));
            this.failure = failure;
            this.failAfterRows = failAfterRows;
        }

        static ScriptedCursor rows(String[]... rows) {
            return new ScriptedCursor(rows, null, false);
        }

        static ScriptedCursor failAfter(String[]... rows) {
            return new ScriptedCursor(rows, new IllegalStateException("provider failed"), true);
        }

        @Override
        public String[] nextRow() {
            if (failure != null && (!failAfterRows || rows.isEmpty())) {
                throw failure;
            }
            return rows.pollFirst();
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    private static String[] row(String path, String name, String size, String duration) {
        return new String[] {path, name, size, duration};
    }

    private static String[][] rowsRange(int from, int count) {
        String[][] result = new String[count][];
        for (int i = 0; i < count; i++) {
            int index = from + i;
            result[i] = row("/storage/Movies/v" + index + ".mp4", "v" + index + ".mp4", "100", "10");
        }
        return result;
    }

    private static MediaScanEngine.Query two(ScriptedCursor first, ScriptedCursor second) {
        return index -> index == 0 ? first : second;
    }

    private static int dataLines(String wire) {
        String[] lines = wire.split("\n", -1);
        int count = 0;
        for (int i = 1; i < lines.length; i++) {
            if (!lines[i].isEmpty() && lines[i].split("\t", -1).length == 4) {
                count++;
            }
        }
        return count;
    }

    @Test
    public void successfulEmptyScanIsDistinctFromNullCursorAndException() {
        AtomicInteger revoked = new AtomicInteger();
        String empty = MediaScanEngine.scan(
                "full", two(ScriptedCursor.rows(), ScriptedCursor.rows()), revoked::incrementAndGet);
        assertEquals("v1\tfull\t1\n", empty);
        assertEquals(0, revoked.get());

        ScriptedCursor first = ScriptedCursor.rows();
        ScriptedCursor second = ScriptedCursor.rows();
        String nullCursor = MediaScanEngine.scan(
                "full",
                index -> index == 0 ? first : null,
                revoked::incrementAndGet);
        assertEquals(ERROR, nullCursor);
        assertTrue(first.closed);

        String beforeFirstRow = MediaScanEngine.scan(
                "full",
                index -> {
                    throw new IllegalStateException("query failed before first row");
                },
                revoked::incrementAndGet);
        assertEquals(ERROR, beforeFirstRow);
        assertFalse(empty.equals(nullCursor));
        assertFalse(empty.equals(beforeFirstRow));
        assertEquals(0, dataLines(nullCursor));
        assertEquals(0, dataLines(beforeFirstRow));
    }

    @Test
    public void nullCursorInFirstCollectionDoesNotQuerySecond() {
        AtomicInteger queried = new AtomicInteger();
        String wire = MediaScanEngine.scan(
                "full",
                index -> {
                    queried.incrementAndGet();
                    return null;
                },
                () -> {});
        assertEquals(ERROR, wire);
        assertEquals(1, queried.get());
        assertEquals(0, dataLines(wire));
    }

    @Test
    public void exceptionAfterRowsDiscardsPartialRowsAndClosesCursor() {
        ScriptedCursor failing = ScriptedCursor.failAfter(
                row("/storage/Movies/a.mp4", "a.mp4", "10", "2"),
                row("/storage/Movies/b.mp4", "b.mp4", "20", "4"));
        String wire = MediaScanEngine.scan(
                "full", index -> index == 0 ? failing : ScriptedCursor.rows(), () -> {});
        assertEquals(ERROR, wire);
        assertTrue(failing.closed);
        assertEquals(0, dataLines(wire));
    }

    @Test
    public void revokedAccessDuringQueryReturnsNoneAndRequestsPermissionsOnce() {
        AtomicInteger revoked = new AtomicInteger();
        String wire = MediaScanEngine.scan(
                "full",
                index -> {
                    throw new SecurityException("revoked while querying");
                },
                revoked::incrementAndGet);
        assertEquals("v1\tnone\t0\n", wire);
        assertEquals(1, revoked.get());
        assertEquals(0, dataLines(wire));
    }

    @Test
    public void midCursorSecurityExceptionClosesCursorAndDropsRows() {
        AtomicInteger revoked = new AtomicInteger();
        ScriptedCursor cursor = new ScriptedCursor(
                rowsRange(0, 2), new SecurityException("revoked"), true);
        String wire = MediaScanEngine.scan(
                "full",
                index -> index == 0 ? cursor : ScriptedCursor.rows(),
                revoked::incrementAndGet);
        assertEquals("v1\tnone\t0\n", wire);
        assertEquals(1, revoked.get());
        assertTrue(cursor.closed);
        assertEquals(0, dataLines(wire));
    }

    @Test
    public void limitAllowsExactly200RowsAndMarks201AsIncomplete() {
        ScriptedCursor exactFirst = ScriptedCursor.rows(rowsRange(0, 120));
        ScriptedCursor exactSecond = ScriptedCursor.rows(rowsRange(120, 80));
        String exact = MediaScanEngine.scan(
                "full", two(exactFirst, exactSecond), () -> {});
        assertTrue(exact.startsWith("v1\tfull\t1\n"));
        assertEquals(200, dataLines(exact));
        assertTrue(exactFirst.closed);
        assertTrue(exactSecond.closed);

        ScriptedCursor overFirst = ScriptedCursor.rows(rowsRange(0, 201));
        ScriptedCursor overSecond = ScriptedCursor.rows(rowsRange(201, 5));
        String over = MediaScanEngine.scan("full", two(overFirst, overSecond), () -> {});
        assertTrue(over.startsWith("v1\tfull\t0\n"));
        assertEquals(200, dataLines(over));
        assertTrue(over.contains("v199.mp4"));
        assertFalse(over.contains("v200.mp4"));
        assertTrue(overFirst.closed);
        assertFalse(overSecond.closed);

        ScriptedCursor capped = ScriptedCursor.rows(rowsRange(0, 200));
        ScriptedCursor extraInSecond = ScriptedCursor.rows(rowsRange(200, 1));
        String boundary = MediaScanEngine.scan("full", two(capped, extraInSecond), () -> {});
        assertTrue(boundary.startsWith("v1\tfull\t0\n"));
        assertEquals(200, dataLines(boundary));
        assertTrue(extraInSecond.closed);
    }

    @Test
    public void partialAccessKeepsPartialHeaderAndCompleteFlag() {
        String wire = MediaScanEngine.scan(
                "partial",
                two(
                        ScriptedCursor.rows(row("/storage/Movies/a.mp4", "a.mp4", "10", "2")),
                        ScriptedCursor.rows()),
                () -> {});
        assertEquals(
                "v1\tpartial\t1\n/storage/Movies/a.mp4\ta.mp4\t10\t2\n",
                wire);
    }

    @Test
    public void wireFieldsAreEscapedAndNonPositiveSizesNormalized() {
        String wire = MediaScanEngine.scan(
                "full",
                two(
                        ScriptedCursor.rows(
                                row(
                                        "/storage/a\tb\\c\n.mp4",
                                        "na\rme\\x",
                                        "123",
                                        "0"),
                                row("/storage/zero.mp4", "zero.mp4", "-5", "abc")),
                        ScriptedCursor.rows()),
                () -> {});
        assertEquals(
                "v1\tfull\t1\n"
                        + "/storage/a\\tb\\\\c\\n.mp4\tna\\rme\\\\x\t123\t-1\n"
                        + "/storage/zero.mp4\tzero.mp4\t-1\t-1\n",
                wire);
    }

    @Test
    public void malformedRowShapeIsProviderError() {
        ScriptedCursor malformed = ScriptedCursor.rows(new String[] {"/a.mp4", "a.mp4", "1"});
        String wire = MediaScanEngine.scan(
                "full", index -> index == 0 ? malformed : ScriptedCursor.rows(), () -> {});
        assertEquals(ERROR, wire);
        assertTrue(malformed.closed);
        assertEquals(0, dataLines(wire));
    }
}
