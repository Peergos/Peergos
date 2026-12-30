package peergos.server.webdav.caldav;

import java.time.*;
import java.util.*;
import java.util.function.Function;
import java.util.stream.*;

/**
 * Just enough iCalendar to pick a storage shard for a PUT, find a UID, and answer a
 * time-range filter.
 *
 * Anything that cannot be read confidently is reported as absent, and callers treat
 * absent as "matches", so a calendar-query is never wrong by omission: an over-broad
 * result is legal because the client filters again, whereas a wrong exclusion silently
 * hides an event.
 */
public final class ICal {

    public static final class Property {
        public final String name;
        public final Map<String, String> params;
        public final String value;

        public Property(String name, Map<String, String> params, String value) {
            this.name = name;
            this.params = params;
            this.value = value;
        }

        public Optional<String> param(String name) {
            return Optional.ofNullable(params.get(name.toUpperCase()));
        }
    }

    public static final class Component {
        public final String name;
        public final List<Property> properties;
        public final List<Component> children;

        public Component(String name, List<Property> properties, List<Component> children) {
            this.name = name;
            this.properties = properties;
            this.children = children;
        }

        public Optional<Property> property(String name) {
            return properties.stream().filter(p -> p.name.equals(name)).findFirst();
        }

        public Optional<String> value(String name) {
            return property(name).map(p -> p.value);
        }

        public List<Component> children(String name) {
            return children.stream().filter(c -> c.name.equals(name)).collect(Collectors.toList());
        }

        /** The components a CalDAV comp-filter can name inside a VCALENDAR. */
        public List<Component> scheduleComponents() {
            return children.stream()
                    .filter(c -> ! c.name.equals("VTIMEZONE"))
                    .collect(Collectors.toList());
        }
    }

    /** Everything the bridge needs to know about one calendar object. */
    public static final class Summary {
        public final Optional<String> uid;
        /** The component type of the first non-VTIMEZONE component, e.g. VEVENT. */
        public final Optional<String> componentType;
        /** True if any component carries an RRULE or RDATE, so it belongs in recurring/. */
        public final boolean recurring;
        /** Absent when the start could not be read, or when the object recurs without end. */
        public final Optional<Instant> start;
        public final Optional<Instant> end;
        /** True if the start is a floating time, so start and end are only right to within a day. */
        public final boolean floating;

        public Summary(Optional<String> uid,
                       Optional<String> componentType,
                       boolean recurring,
                       Optional<Instant> start,
                       Optional<Instant> end,
                       boolean floating) {
            this.uid = uid;
            this.componentType = componentType;
            this.recurring = recurring;
            this.start = start;
            this.end = end;
            this.floating = floating;
        }

        /**
         * Conservative overlap test: anything we could not parse, and anything that
         * recurs, is reported as overlapping. A floating time is read as UTC, but it means
         * that wall clock wherever the client is, so it is widened by the furthest any zone
         * is from UTC.
         */
        public boolean overlaps(Optional<Instant> rangeStart, Optional<Instant> rangeEnd) {
            if (recurring || start.isEmpty())
                return true;
            Duration slack = floating ? Duration.ofHours(14) : Duration.ZERO;
            Instant from = start.get().minus(slack);
            Instant to = end.orElse(start.get()).plus(slack);
            if (rangeEnd.isPresent() && ! from.isBefore(rangeEnd.get()))
                return false;
            if (rangeStart.isPresent() && to.isBefore(rangeStart.get()))
                return false;
            return true;
        }
    }

    private ICal() {}

    /** Undoes RFC 5545 line folding: a CRLF followed by a space or tab is a continuation. */
    public static List<String> unfold(String ics) {
        List<String> lines = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (String raw : ics.split("\r\n|\n|\r")) {
            if (! raw.isEmpty() && (raw.charAt(0) == ' ' || raw.charAt(0) == '\t')) {
                current.append(raw, 1, raw.length());
            } else {
                if (current.length() > 0)
                    lines.add(current.toString());
                current = new StringBuilder(raw);
            }
        }
        if (current.length() > 0)
            lines.add(current.toString());
        return lines;
    }

    /** Parses the outermost VCALENDAR, or empty if the bytes are not iCalendar at all. */
    public static Optional<Component> parse(String ics) {
        Deque<String> names = new ArrayDeque<>();
        Deque<List<Property>> properties = new ArrayDeque<>();
        Deque<List<Component>> children = new ArrayDeque<>();
        Component outermost = null;
        for (String line : unfold(ics)) {
            Optional<Property> parsed = parseProperty(line);
            if (parsed.isEmpty())
                continue;
            Property p = parsed.get();
            if (p.name.equals("BEGIN")) {
                names.push(p.value.toUpperCase());
                properties.push(new ArrayList<>());
                children.push(new ArrayList<>());
            } else if (p.name.equals("END")) {
                if (names.isEmpty() || ! names.peek().equals(p.value.toUpperCase()))
                    return Optional.empty();
                Component done = new Component(names.pop(), properties.pop(), children.pop());
                if (children.isEmpty())
                    outermost = done;
                else
                    children.peek().add(done);
            } else if (! properties.isEmpty()) {
                properties.peek().add(p);
            }
        }
        return names.isEmpty() ? Optional.ofNullable(outermost) : Optional.empty();
    }

    /**
     * name[;param=value]*:value, where a colon inside a quoted parameter is not the separator.
     *
     * Public because vCard shares this grammar, so the CardDAV side reads a content line
     * with the same code rather than a second implementation of it.
     */
    public static Optional<Property> parseProperty(String line) {
        boolean quoted = false;
        int colon = -1;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '"')
                quoted = ! quoted;
            else if (c == ':' && ! quoted) {
                colon = i;
                break;
            }
        }
        if (colon < 0)
            return Optional.empty();
        String value = line.substring(colon + 1);
        String[] nameAndParams = splitParams(line.substring(0, colon));
        Map<String, String> params = new LinkedHashMap<>();
        for (int i = 1; i < nameAndParams.length; i++) {
            String param = nameAndParams[i];
            int eq = param.indexOf('=');
            if (eq < 0)
                continue;
            String pv = param.substring(eq + 1);
            if (pv.length() > 1 && pv.charAt(0) == '"' && pv.endsWith("\""))
                pv = pv.substring(1, pv.length() - 1);
            // vCard 3.0 repeats a parameter where 4.0 gives it one comma separated value, so
            // repeats are joined into that same form rather than the last one winning.
            params.merge(param.substring(0, eq).trim().toUpperCase(), pv, (first, next) -> first + "," + next);
        }
        return Optional.of(new Property(nameAndParams[0].trim().toUpperCase(), params, value));
    }

    private static String[] splitParams(String nameAndParams) {
        List<String> parts = new ArrayList<>();
        boolean quoted = false;
        int start = 0;
        for (int i = 0; i < nameAndParams.length(); i++) {
            char c = nameAndParams.charAt(i);
            if (c == '"')
                quoted = ! quoted;
            else if (c == ';' && ! quoted) {
                parts.add(nameAndParams.substring(start, i));
                start = i + 1;
            }
        }
        parts.add(nameAndParams.substring(start));
        return parts.toArray(new String[0]);
    }

    public static Summary summarise(String ics) {
        return parse(ics).map(ICal::summarise).orElseGet(() ->
                new Summary(Optional.empty(), Optional.empty(), false, Optional.empty(), Optional.empty(), false));
    }

    public static Summary summarise(Component vcalendar) {
        List<Component> parts = vcalendar.scheduleComponents();
        if (parts.isEmpty())
            return new Summary(Optional.empty(), Optional.empty(), false, Optional.empty(), Optional.empty(), false);
        boolean recurring = parts.stream()
                .anyMatch(c -> c.property("RRULE").isPresent() || c.property("RDATE").isPresent());
        Component first = parts.get(0);
        TimeZones zones = TimeZones.of(vcalendar);
        Function<Property, Optional<Instant>> instant = p -> toInstant(p, zones, ZoneOffset.UTC);
        Optional<Property> dtstart = first.property("DTSTART");
        Optional<Instant> start = dtstart.flatMap(instant);
        Optional<Instant> end = first.property("DTEND").flatMap(instant)
                .or(() -> first.property("DUE").flatMap(instant))
                .or(() -> start.flatMap(s -> first.value("DURATION")
                        .flatMap(ICal::parseDuration)
                        .map(s::plus)));
        boolean floating = dtstart.or(() -> first.property("DUE")).map(ICal::isFloating).orElse(false);
        return new Summary(first.value("UID"), Optional.of(first.name), recurring, start, end, floating);
    }

    /**
     * The UTC year and month a non-recurring event is stored under, matching what the web
     * calendar app writes: it takes the UTC calendar fields of the event start, and names
     * the month 1-based and unpadded.
     */
    public static Optional<YearMonth> shard(Summary summary) {
        return summary.start.map(i -> YearMonth.from(i.atZone(ZoneOffset.UTC)));
    }

    /**
     * DATE, DATE-TIME with a trailing Z, or a local DATE-TIME read in its TZID. A local
     * time with no TZID is floating, and on the server, which has no zone of its own to
     * read it in, it is read as UTC.
     */
    public static Optional<Instant> toInstant(Property property) {
        return toInstant(property, TimeZones.none(), ZoneOffset.UTC);
    }

    /**
     * As {@link #toInstant(Property)}, with a TZID resolved against the object's own
     * zones, and a floating time read in {@code floating}, the zone of whoever is looking
     * at it. A TZID that cannot be placed is read as floating too, which is what the web
     * calendar app does with one.
     */
    public static Optional<Instant> toInstant(Property property, TimeZones zones, ZoneId floating) {
        String v = property.value.trim();
        Optional<String> tzid = property.param("TZID");
        try {
            if (v.length() == 8) {
                // A date names a day, not an instant, so it is placed at the start of that
                // day in its zone if it names one, and otherwise at UTC midnight, which is
                // where an all-day event is kept.
                LocalDate date = LocalDate.parse(v, java.time.format.DateTimeFormatter.BASIC_ISO_DATE);
                return Optional.of(tzid.flatMap(z -> zones.instant(z, date.atStartOfDay()))
                        .orElse(date.atStartOfDay(ZoneOffset.UTC).toInstant()));
            }
            boolean utc = v.endsWith("Z");
            Optional<LocalDateTime> local = localDateTime(utc ? v.substring(0, v.length() - 1) : v);
            if (local.isEmpty())
                return Optional.empty();
            if (utc)
                return Optional.of(local.get().toInstant(ZoneOffset.UTC));
            return Optional.of(tzid.flatMap(z -> zones.instant(z, local.get()))
                    .orElseGet(() -> local.get().atZone(floating).toInstant()));
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    /** True for a DATE-TIME with neither a Z nor a TZID, which means the same wall clock in any zone. */
    public static boolean isFloating(Property property) {
        String v = property.value.trim();
        return v.length() == 15 && property.param("TZID").isEmpty();
    }

    /** The day a DATE names, yyyyMMdd. */
    public static Optional<LocalDate> localDate(String v) {
        return v.length() == 8 ? localDateTime(v + "T000000").map(LocalDateTime::toLocalDate) : Optional.empty();
    }

    /** A DATE-TIME's local part, yyyyMMdd'T'HHmmss, with no zone. */
    public static Optional<LocalDateTime> localDateTime(String v) {
        if (v.length() != 15 || v.charAt(8) != 'T')
            return Optional.empty();
        try {
            return Optional.of(LocalDateTime.of(
                    Integer.parseInt(v.substring(0, 4)),
                    Integer.parseInt(v.substring(4, 6)),
                    Integer.parseInt(v.substring(6, 8)),
                    Integer.parseInt(v.substring(9, 11)),
                    Integer.parseInt(v.substring(11, 13)),
                    Integer.parseInt(v.substring(13, 15))));
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    /**
     * RFC 5545 durations, which unlike ISO 8601 allow weeks and disallow months. A number of
     * more than nine digits is not read, as long ones overflow a Duration.
     */
    public static Optional<Duration> parseDuration(String value) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("([+-])?P(?:(\\d{1,9})W)?(?:(\\d{1,9})D)?(?:T(?:(\\d{1,9})H)?(?:(\\d{1,9})M)?(?:(\\d{1,9})S)?)?")
                .matcher(value.trim());
        if (! m.matches())
            return Optional.empty();
        Duration d = Duration.ZERO
                .plusDays(7L * number(m.group(2)) + number(m.group(3)))
                .plusHours(number(m.group(4)))
                .plusMinutes(number(m.group(5)))
                .plusSeconds(number(m.group(6)));
        return Optional.of("-".equals(m.group(1)) ? d.negated() : d);
    }

    private static long number(String group) {
        return group == null ? 0 : Long.parseLong(group);
    }
}
