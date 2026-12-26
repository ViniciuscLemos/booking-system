package io.github.viniciusclemos.booking.api;

/**
 * One value of a CSV line. The name and the phone come from whoever booked, so a value that
 * starts like a formula gets a ' in front: "=HYPERLINK(...)" typed as a name on the booking
 * page must not run when the owner opens the month in Excel.
 */
final class CsvField {

    private CsvField() {
    }

    static String of(String value) {
        if (value == null) return "";
        String safe = !value.isEmpty() && "=+-@\t\r".indexOf(value.charAt(0)) >= 0 ? "'" + value : value;
        return safe.matches("(?s).*[\",\r\n].*") ? '"' + safe.replace("\"", "\"\"") + '"' : safe;
    }
}
