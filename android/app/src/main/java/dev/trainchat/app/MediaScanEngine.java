package dev.trainchat.app;

/**
 * Pure-Java MediaStore scan collector (R19).
 *
 * <p>Builds the wire response parsed by Rust {@code parse_media_scan}: the
 * first line is {@code v1\t<full|partial|none|error>\t<complete>}, followed by
 * one {@code path\tname\tsize\tduration} line per video. Any failed collection
 * (null cursor or provider exception) yields an error response without rows,
 * and revoked access yields {@code none} after requesting permissions. Only a
 * complete full-access response is safe for deletion planning in Rust; an
 * empty successful scan ({@code full\t1}) is distinct from provider failure
 * ({@code error}).
 */
final class MediaScanEngine {
    /** Scan ceiling shared with the Kotlin reference scanner (200 rows). */
    static final int LIMIT = 200;
    static final String COLLECTION_ERROR = "ошибка чтения MediaStore";

    /** Minimal row cursor abstraction over Android's {@code Cursor}. */
    interface RowCursor {
        /** Returns {@code {path, name, size, duration}} for the next row, or null at the end. */
        String[] nextRow();

        void close();
    }

    /** Queries one of the two MediaStore video collections (0 external, 1 internal). */
    interface Query {
        RowCursor query(int collectionIndex) throws RuntimeException;
    }

    private MediaScanEngine() {}

    static String scan(String level, Query query, Runnable onAccessRevoked) {
        String normalizedLevel = "partial".equals(level) ? "partial" : "full";
        StringBuilder rows = new StringBuilder();
        int found = 0;
        boolean truncated = false;
        for (int collection = 0; collection < 2 && !truncated; collection++) {
            RowCursor cursor = null;
            try {
                cursor = query.query(collection);
                if (cursor == null) {
                    return error(COLLECTION_ERROR);
                }
                while (true) {
                    if (found >= LIMIT) {
                        if (cursor.nextRow() != null) {
                            truncated = true;
                        }
                        break;
                    }
                    String[] row = cursor.nextRow();
                    if (row == null) {
                        break;
                    }
                    if (row.length < 4) {
                        return error(COLLECTION_ERROR);
                    }
                    rows.append(escape(row[0] == null ? "" : row[0])).append('\t')
                            .append(escape(row[1] == null ? "" : row[1])).append('\t')
                            .append(positiveLong(row[2])).append('\t')
                            .append(positiveLong(row[3])).append('\n');
                    found++;
                }
            } catch (SecurityException revoked) {
                try {
                    if (onAccessRevoked != null) {
                        onAccessRevoked.run();
                    }
                } catch (RuntimeException ignored) {
                    // Permission request cannot be shown (activity gone).
                }
                return header("none", false);
            } catch (RuntimeException failure) {
                // Null cursor and provider errors must never look like a
                // successful empty scan: Rust will not delete indexed movies.
                return error(COLLECTION_ERROR);
            } finally {
                if (cursor != null) {
                    try {
                        cursor.close();
                    } catch (RuntimeException ignored) {
                        // Closing a failed cursor must not mask the scan result.
                    }
                }
            }
        }
        return header(normalizedLevel, !truncated) + rows.toString();
    }

    static String header(String level, boolean complete) {
        return "v1\t" + level + "\t" + (complete ? "1" : "0") + "\n";
    }

    static String error(String message) {
        return header("error", false) + escape(message) + "\n";
    }

    private static long positiveLong(String raw) {
        if (raw == null) {
            return -1;
        }
        try {
            long value = Long.parseLong(raw.trim());
            return value > 0 ? value : -1;
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    /** Escapes wire fields: {@code \}, LF, TAB, CR. */
    static String escape(String value) {
        StringBuilder out = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '\\':
                    out.append("\\\\");
                    break;
                case '\n':
                    out.append("\\n");
                    break;
                case '\t':
                    out.append("\\t");
                    break;
                case '\r':
                    out.append("\\r");
                    break;
                default:
                    out.append(c);
                    break;
            }
        }
        return out.toString();
    }
}
