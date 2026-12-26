package dev.idempledgr.interbank;

import java.util.regex.Pattern;

final class Checks {
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9@._-]{0,63}");

    private Checks() {}

    /** Letters, digits and @ . _ - only, so names are safe in the journal. */
    static String name(String s) {
        if (s == null || !NAME.matcher(s).matches()) throw new IllegalArgumentException("invalid name: " + s);
        return s;
    }
}
