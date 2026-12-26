package io.github.viniciusclemos.booking.api;

import io.github.viniciusclemos.booking.scheduling.NotFound;
import io.github.viniciusclemos.booking.scheduling.SchedulingService;
import io.github.viniciusclemos.booking.store.CalendarStore;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;

/**
 * The month in numbers for the owner: how many came, how much it made, who didn't show up,
 * who cancelled, and how it splits by person, service, weekday and hour. Money counts only
 * the bookings that happened (confirmed, time passed, not a no-show), at the price they
 * were booked for.
 */
@RestController
@RequestMapping("/api/admin")
public class ReportController {

    private final JdbcClient db;
    private final CalendarStore calendars;
    private final SchedulingService scheduling;

    public ReportController(JdbcClient db, CalendarStore calendars, SchedulingService scheduling) {
        this.db = db;
        this.calendars = calendars;
        this.scheduling = scheduling;
    }

    public record NoShow(boolean noShow) {
    }

    @PostMapping("/bookings/{id}/no-show")
    ResponseEntity<Void> noShow(@PathVariable long id, @RequestBody NoShow body) {
        if (!calendars.markNoShow(id, body.noShow(), scheduling.now())) {
            throw new NotFound("No confirmed booking with that id whose time has passed");
        }
        return ResponseEntity.noContent().build();
    }

    public record Client(int visits, int noShows, int cancelled, int coming, LocalDate firstVisit, LocalDate lastVisit,
                         String lastService, String usualService, long spentCents, Integer everyDays, LocalDate dueAround) {

        /**
         * How often they come: the days from the first visit to the last, split by the gaps
         * between visits. Someone who came on 14 Sept and 12 Oct comes about every 28 days,
         * so the next one is due around 9 Nov. With one visit or none there's no rhythm yet.
         */
        static Client of(int visits, int noShows, int cancelled, int coming, LocalDate first, LocalDate last,
                         String lastService, String usualService, long spentCents) {
            Integer every = null;
            LocalDate due = null;
            if (visits >= 2 && first != null && last != null && last.isAfter(first)) {
                every = (int) Math.round((double) java.time.temporal.ChronoUnit.DAYS.between(first, last) / (visits - 1));
                due = last.plusDays(every);
            }
            return new Client(visits, noShows, cancelled, coming, first, last, lastService, usualService, spentCents, every, due);
        }
    }

    /**
     * One client's past at this place, found by the phone (the one thing everyone types the
     * same way, give or take the brackets and a +55): how many times they came, didn't come or
     * cancelled, and what they usually have.
     */
    @GetMapping("/clients")
    Client client(@RequestParam String phone) {
        String digits = phone.replaceAll("\\D", "");
        if (digits.length() < 8) throw new IllegalArgumentException("That doesn't look like a phone number");
        var params = java.util.Map.<String, Object>of("phone", digits.substring(Math.max(0, digits.length() - 11)),
                "now", scheduling.now());
        String mine = "right(regexp_replace(b.client_phone, '\\D', '', 'g'), 11) = :phone";
        String happened = "b.status = 'CONFIRMED' AND NOT b.no_show AND b.starts < :now";
        return db.sql("""
                        SELECT count(*) FILTER (WHERE %2$s) AS visits,
                               count(*) FILTER (WHERE b.status = 'CONFIRMED' AND b.no_show) AS no_shows,
                               count(*) FILTER (WHERE b.status = 'CANCELLED') AS cancelled,
                               count(*) FILTER (WHERE b.status = 'CONFIRMED' AND b.starts >= :now) AS coming,
                               min(b.starts) FILTER (WHERE %2$s) AS first_visit,
                               max(b.starts) FILTER (WHERE %2$s) AS last_visit,
                               (SELECT s.name FROM booking b JOIN service s ON s.id = b.service_id
                                WHERE %1$s AND %2$s ORDER BY b.starts DESC LIMIT 1) AS last_service,
                               (SELECT s.name FROM booking b JOIN service s ON s.id = b.service_id
                                WHERE %1$s AND %2$s GROUP BY s.name ORDER BY count(*) DESC, max(b.starts) DESC LIMIT 1) AS usual_service,
                               coalesce(sum(b.price_cents) FILTER (WHERE %2$s), 0) AS spent_cents
                        FROM booking b WHERE %1$s""".formatted(mine, happened))
                .params(params)
                .query((rs, n) -> Client.of(rs.getInt("visits"), rs.getInt("no_shows"), rs.getInt("cancelled"), rs.getInt("coming"),
                        day(rs.getTimestamp("first_visit")), day(rs.getTimestamp("last_visit")),
                        rs.getString("last_service"), rs.getString("usual_service"), rs.getLong("spent_cents")))
                .single();
    }

    public record Away(String name, String phone, LocalDate lastVisit, int visits, String lastService) {
    }

    /**
     * Regulars who stopped coming: at least two visits, the last one more than `days` ago and
     * nothing booked since. Most recently gone first, since those are the easiest to bring back.
     * The same person typed with or without the +55 is one client, like in the lookup above.
     */
    @GetMapping("/clients/away")
    List<Away> away(@RequestParam(defaultValue = "45") int days) {
        if (days < 14 || days > 365) throw new IllegalArgumentException("Pick between 14 and 365 days");
        var now = scheduling.now();
        return db.sql("""
                        WITH b AS (
                          SELECT right(regexp_replace(b.client_phone, '\\D', '', 'g'), 11) AS phone, b.client_name, b.client_phone,
                                 b.starts, b.status, b.no_show, s.name AS service
                          FROM booking b JOIN service s ON s.id = b.service_id
                        ), visits AS (
                          SELECT phone, count(*) AS visits, max(starts) AS last_visit FROM b
                          WHERE status = 'CONFIRMED' AND NOT no_show AND starts < :now GROUP BY phone
                        )
                        SELECT (SELECT client_name FROM b WHERE b.phone = v.phone ORDER BY starts DESC LIMIT 1) AS name,
                               (SELECT client_phone FROM b WHERE b.phone = v.phone ORDER BY starts DESC LIMIT 1) AS phone,
                               v.last_visit, v.visits,
                               (SELECT service FROM b WHERE b.phone = v.phone AND starts = v.last_visit LIMIT 1) AS last_service
                        FROM visits v
                        WHERE v.visits >= 2 AND v.last_visit < :since
                          AND NOT EXISTS (SELECT 1 FROM b WHERE b.phone = v.phone AND status = 'CONFIRMED' AND starts >= :now)
                        ORDER BY v.last_visit DESC LIMIT 30""")
                .param("now", now).param("since", now.minusDays(days))
                .query((rs, n) -> new Away(rs.getString("name"), rs.getString("phone"), day(rs.getTimestamp("last_visit")),
                        rs.getInt("visits"), rs.getString("last_service")))
                .list();
    }

    public record Due(String name, String phone, LocalDate lastVisit, int visits, String lastService,
                      int everyDays, LocalDate dueAround) {
    }

    /**
     * Regulars whose next visit is about due, at the pace they've kept (the same rhythm as the
     * client lookup), with nothing booked: due within the next `days`, or late by up to two
     * weeks. Later than that they're more "away" than "due", and that list covers them.
     * Soonest first, so the top of the list is who to message today.
     */
    @GetMapping("/clients/due")
    List<Due> due(@RequestParam(defaultValue = "7") int days) {
        if (days < 1 || days > 31) throw new IllegalArgumentException("Pick between 1 and 31 days");
        var now = scheduling.now();
        LocalDate today = now.toLocalDate();
        return db.sql("""
                        WITH b AS (
                          SELECT right(regexp_replace(b.client_phone, '\\D', '', 'g'), 11) AS phone, b.client_name, b.client_phone,
                                 b.starts, b.status, b.no_show, s.name AS service
                          FROM booking b JOIN service s ON s.id = b.service_id
                        ), visits AS (
                          SELECT phone, count(*) AS visits, min(starts) AS first_visit, max(starts) AS last_visit FROM b
                          WHERE status = 'CONFIRMED' AND NOT no_show AND starts < :now GROUP BY phone
                        )
                        SELECT (SELECT client_name FROM b WHERE b.phone = v.phone ORDER BY starts DESC LIMIT 1) AS name,
                               (SELECT client_phone FROM b WHERE b.phone = v.phone ORDER BY starts DESC LIMIT 1) AS phone,
                               v.visits, v.first_visit, v.last_visit,
                               (SELECT service FROM b WHERE b.phone = v.phone AND starts = v.last_visit LIMIT 1) AS last_service
                        FROM visits v
                        WHERE v.visits >= 2
                          AND NOT EXISTS (SELECT 1 FROM b WHERE b.phone = v.phone AND status = 'CONFIRMED' AND starts >= :now)""")
                .param("now", now)
                .query((rs, n) -> {
                    Client rhythm = Client.of(rs.getInt("visits"), 0, 0, 0, day(rs.getTimestamp("first_visit")),
                            day(rs.getTimestamp("last_visit")), rs.getString("last_service"), null, 0);
                    if (rhythm.dueAround() == null) return null;
                    return new Due(rs.getString("name"), rs.getString("phone"), rhythm.lastVisit(), rhythm.visits(),
                            rhythm.lastService(), rhythm.everyDays(), rhythm.dueAround());
                })
                .list().stream()
                .filter(java.util.Objects::nonNull)
                .filter(d -> !d.dueAround().isBefore(today.minusDays(14)) && !d.dueAround().isAfter(today.plusDays(days)))
                .sorted(java.util.Comparator.comparing(Due::dueAround).thenComparing(Due::name))
                .limit(30)
                .toList();
    }

    private static LocalDate day(java.sql.Timestamp t) {
        return t == null ? null : t.toLocalDateTime().toLocalDate();
    }

    public record Totals(int done, int coming, int noShows, int cancelledByClient, int cancelledByStaff, long earnedCents,
                         int newClients) {
    }

    public record Line(String name, int done, long earnedCents) {
    }

    public record Slot(int value, int done) {
    }

    public record Report(String month, Totals totals, Totals previous, List<Line> people, List<Line> services,
                         List<Slot> weekdays, List<Slot> hours) {
    }

    @GetMapping("/report")
    Report report(@RequestParam String month) {
        YearMonth ym = month(month);
        LocalDate from = ym.atDay(1);
        LocalDate to = ym.plusMonths(1).atDay(1);
        var now = scheduling.now();
        // "happened": confirmed, already started, and the client came
        String happened = "b.status = 'CONFIRMED' AND NOT b.no_show AND b.starts < :now";
        String in = "b.starts >= :from AND b.starts < :to";

        List<Line> people = db.sql("""
                        SELECT p.name, count(*) AS done, coalesce(sum(b.price_cents), 0) AS earned_cents
                        FROM booking b JOIN professional p ON p.id = b.professional_id
                        WHERE %s AND %s GROUP BY p.name ORDER BY earned_cents DESC, p.name""".formatted(in, happened))
                .param("from", from.atStartOfDay()).param("to", to.atStartOfDay()).param("now", now)
                .query(Line.class).list();
        List<Line> services = db.sql("""
                        SELECT s.name, count(*) AS done, coalesce(sum(b.price_cents), 0) AS earned_cents
                        FROM booking b JOIN service s ON s.id = b.service_id
                        WHERE %s AND %s GROUP BY s.name ORDER BY done DESC, s.name""".formatted(in, happened))
                .param("from", from.atStartOfDay()).param("to", to.atStartOfDay()).param("now", now)
                .query(Line.class).list();
        // every weekday and every hour, the empty ones as zero, so the bars line up
        List<Slot> weekdays = db.sql("""
                        SELECT d AS value, count(b.id) AS done FROM generate_series(1, 7) AS d
                        LEFT JOIN booking b ON extract(isodow FROM b.starts) = d AND %s AND %s
                        GROUP BY d ORDER BY d""".formatted(in, happened))
                .param("from", from.atStartOfDay()).param("to", to.atStartOfDay()).param("now", now)
                .query(Slot.class).list();
        List<Slot> hours = db.sql("""
                        SELECT h AS value, count(b.id) AS done FROM generate_series(7, 21) AS h
                        LEFT JOIN booking b ON extract(hour FROM b.starts) = h AND %s AND %s
                        GROUP BY h ORDER BY h""".formatted(in, happened))
                .param("from", from.atStartOfDay()).param("to", to.atStartOfDay()).param("now", now)
                .query(Slot.class).list();

        return new Report(ym.toString(), totals(from, to), totals(from.minusMonths(1), from), people, services,
                weekdays, hours);
    }

    /**
     * The same month as a spreadsheet, one booking per line, for the accountant or for paying
     * each person their share. Every booking is there with what became of it, so the ones that
     * made no money can be told from the ones that are missing.
     */
    @GetMapping("/report/bookings.csv")
    ResponseEntity<String> spreadsheet(@RequestParam String month) {
        YearMonth ym = month(month);
        var now = scheduling.now();
        StringBuilder out = new StringBuilder("Date,Time,Client,Phone,Service,With,Price,Status\r\n");
        db.sql("""
                        SELECT b.starts, b.client_name, b.client_phone, s.name AS service, p.name AS person, b.price_cents,
                               CASE WHEN b.status = 'CANCELLED' AND b.cancelled_by = 'CLIENT' THEN 'cancelled by client'
                                    WHEN b.status = 'CANCELLED' THEN 'cancelled by staff'
                                    WHEN b.no_show THEN 'no-show'
                                    WHEN b.starts >= :now THEN 'booked'
                                    ELSE 'came' END AS outcome
                        FROM booking b JOIN service s ON s.id = b.service_id JOIN professional p ON p.id = b.professional_id
                        WHERE b.starts >= :from AND b.starts < :to ORDER BY b.starts, p.name, b.id""")
                .param("from", ym.atDay(1).atStartOfDay()).param("to", ym.plusMonths(1).atDay(1).atStartOfDay()).param("now", now)
                .query((rs, n) -> {
                    var starts = rs.getTimestamp("starts").toLocalDateTime();
                    return String.join(",", starts.toLocalDate().toString(), starts.toLocalTime().toString(),
                            CsvField.of(rs.getString("client_name")), CsvField.of(rs.getString("client_phone")),
                            CsvField.of(rs.getString("service")), CsvField.of(rs.getString("person")),
                            java.math.BigDecimal.valueOf(rs.getLong("price_cents"), 2).toPlainString(), rs.getString("outcome"));
                })
                .list().forEach(line -> out.append(line).append("\r\n"));
        return ResponseEntity.ok()
                .header("Content-Type", "text/csv; charset=utf-8")
                .header("Content-Disposition", "attachment; filename=\"bookings-" + ym + ".csv\"")
                // without the mark at the start Excel reads the accents wrong
                .body("\uFEFF" + out);
    }

    private static YearMonth month(String text) {
        try {
            return YearMonth.parse(text);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("Months look like 2026-11");
        }
    }

    /**
     * New clients are the ones whose first visit ever (by phone, like the lookup) fell in the
     * month; someone who booked before and didn't come still counts as new the day they do.
     */
    private Totals totals(LocalDate from, LocalDate to) {
        return db.sql("""
                        SELECT count(*) FILTER (WHERE status = 'CONFIRMED' AND NOT no_show AND starts < :now) AS done,
                               count(*) FILTER (WHERE status = 'CONFIRMED' AND starts >= :now) AS coming,
                               count(*) FILTER (WHERE status = 'CONFIRMED' AND no_show) AS no_shows,
                               count(*) FILTER (WHERE status = 'CANCELLED' AND cancelled_by = 'CLIENT') AS cancelled_by_client,
                               count(*) FILTER (WHERE status = 'CANCELLED' AND cancelled_by <> 'CLIENT') AS cancelled_by_staff,
                               coalesce(sum(price_cents) FILTER (WHERE status = 'CONFIRMED' AND NOT no_show AND starts < :now), 0)
                                   AS earned_cents,
                               (SELECT count(*) FROM (
                                  SELECT min(starts) AS first FROM booking
                                  WHERE status = 'CONFIRMED' AND NOT no_show AND starts < :now
                                  GROUP BY right(regexp_replace(client_phone, '\\D', '', 'g'), 11)) f
                                WHERE f.first >= :from AND f.first < :to) AS new_clients
                        FROM booking WHERE starts >= :from AND starts < :to""")
                .param("from", from.atStartOfDay()).param("to", to.atStartOfDay()).param("now", scheduling.now())
                .query(Totals.class).single();
    }
}
