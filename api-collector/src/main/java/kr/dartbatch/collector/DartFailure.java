package kr.dartbatch.collector;

/** Never carry upstream exception text, URLs or credentials into the job log. */
final class DartFailure extends RuntimeException {
    final String code;

    DartFailure(String code) {
        super(code, null, false, false);
        this.code = code;
    }

    boolean temporary() {
        return switch (code) {
            case "NETWORK", "HTTP_SERVER", "DART_800", "DART_900" -> true;
            default -> false;
        };
    }

    boolean stopBatch() {
        if (code.startsWith("STORAGE")) return true;
        return switch (code) {
            case "RATE_LIMIT", "DART_020", "DART_010", "DART_011", "DART_012", "DART_901",
                    "HTTP_DENIED", "INTERRUPTED", "BUDGET", "STORAGE" -> true;
            default -> false;
        };
    }

    static void require(boolean condition, String code) {
        if (!condition) throw new DartFailure(code);
    }
}
