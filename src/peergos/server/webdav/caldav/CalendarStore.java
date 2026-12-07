package peergos.server.webdav.caldav;

import peergos.shared.user.UserContext;
import peergos.shared.user.fs.FileWrapper;
import peergos.shared.util.Futures;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;

/**
 * The calendar data the web calendar app reads and writes, presented as flat collections.
 *
 * On disk a calendar is sharded by the event's own UTC month, with recurring events pulled
 * out into their own directory:
 * <pre>
 *   &lt;user&gt;/.apps/calendar/data/&lt;dir&gt;/&lt;year&gt;/&lt;month&gt;/&lt;uid&gt;.ics
 *   &lt;user&gt;/.apps/calendar/data/&lt;dir&gt;/recurring/&lt;uid&gt;.ics
 *   &lt;user&gt;/.apps/calendar/data/&lt;dir&gt;/tasks/&lt;uid&gt;.ics
 * </pre>
 * The tasks directory is the bridge's own: CalDAV has no separate home for task lists, so
 * a VTODO belongs to a calendar collection like an event does, but it has no month to be
 * sharded by and the web calendar app has no idea what to do with one.
 *
 * CalDAV wants one flat collection per calendar, so this class hides the sharding: it
 * lists every .ics under a calendar directory as a direct member, and files a new one
 * where the web app would have put it.
 */
public class CalendarStore extends AppDataStore {

    public static final String APP_NAME = "calendar";
    public static final String CALENDAR_INFO_FILENAME = "calendar.inf";
    public static final String RECURRING_DIR = "recurring";
    public static final String TASKS_DIR = "tasks";
    /** Entries another user owns, kept by the web app as a snapshot of their file beside a
     *  pointer back to it. Listed like any other, so they reach a phone the same way the
     *  user's own entries do. */
    public static final String SHARED_DIR = "shared";
    /** The first property of that pointer, which is what tells one of those snapshots
     *  apart from an entry of the user's own. */
    private static final String SHARED_MARKER = "X-PEERGOS-SRC-OWNER:";
    public static final String ICS_SUFFIX = ".ics";
    public static final String TASK_COMPONENT = "VTODO";

    public CalendarStore(UserContext context) {
        super(context, APP_NAME, "calendars", CALENDAR_INFO_FILENAME, ICS_SUFFIX,
                "default", "My Calendar", "#00a9ff");
    }

    /** Every shard at once: one after another, a calendar spanning years costs a round trip per month. */
    @Override
    protected List<ObjectRef> readObjects(String directory) {
        List<CompletableFuture<List<ObjectRef>>> shards = new ArrayList<>();
        for (FileWrapper shard : children(collectionPath(directory))) {
            if (! shard.isDirectory())
                continue;
            String name = shard.getName();
            if (name.equals(RECURRING_DIR) || name.equals(TASKS_DIR) || name.equals(SHARED_DIR)) {
                shards.add(collect(shard, name));
            } else if (isYear(name)) {
                shards.add(childrenAsync(shard).thenCompose(months -> Futures.combineAllInOrder(months.stream()
                                .filter(FileWrapper::isDirectory)
                                .map(month -> collect(month, name + "/" + month.getName()))
                                .collect(Collectors.toList())))
                        .thenApply(CalendarStore::flatten));
            }
        }
        return flatten(Futures.combineAllInOrder(shards).join());
    }

    private static List<ObjectRef> flatten(List<List<ObjectRef>> parts) {
        return parts.stream().flatMap(List::stream).collect(Collectors.toList());
    }

    /**
     * Whether an object matches a query from where it is filed alone, so its content need not be
     * fetched; empty when only the content can say. Only ever answers what shardFor guarantees:
     * tasks and nothing else are in tasks/, and a month holds objects starting in it - give or
     * take a day, for a writer that filed a floating or all-day start by its own zone.
     */
    public static Optional<Boolean> matchesByShard(ObjectRef object, Filter filter) {
        Optional<String> type = filter.componentType();
        if (object.shard.equals(TASKS_DIR))
            return type.isPresent() && ! type.get().equals(TASK_COMPONENT) ? Optional.of(false) : Optional.empty();
        Optional<Instant> monthStart = monthStart(object.shard);
        if (monthStart.isEmpty() && ! object.shard.equals(RECURRING_DIR))
            return Optional.empty();
        if (type.isPresent() && type.get().equals(TASK_COMPONENT))
            return Optional.of(false);
        if (monthStart.isPresent() && filter.rangeEnd().isPresent()
                && ! monthStart.get().minus(Duration.ofDays(1)).isBefore(filter.rangeEnd().get()))
            return Optional.of(false);
        // A query for events alone may match the odd journal entry too, which is allowed:
        // the client filters again.
        if (type.equals(Optional.of("VEVENT")) && filter.rangeStart().isEmpty() && filter.rangeEnd().isEmpty())
            return Optional.of(true);
        return Optional.empty();
    }

    private static Optional<Instant> monthStart(String shard) {
        String[] parts = shard.split("/");
        if (parts.length != 2 || ! isYear(parts[0]))
            return Optional.empty();
        try {
            int month = Integer.parseInt(parts[1]);
            if (month < 1 || month > 12)
                return Optional.empty();
            return Optional.of(java.time.LocalDate.of(Integer.parseInt(parts[0]), month, 1)
                    .atStartOfDay(ZoneOffset.UTC).toInstant());
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }

    @Override
    protected Optional<String> shardFor(byte[] content) {
        String ics = new String(content, StandardCharsets.UTF_8);
        // An entry another user owns is theirs to change, and nothing here can reach them.
        // Filing it by its date would move it out of shared/, losing the pointer to their
        // file and leaving a copy that quietly stops matching it; keeping it where it is
        // would store an edit they never see and the app replaces the next time it looks.
        // So it is listed and readable, and a write of one is refused.
        if (carriesSharedPointer(ics))
            return Optional.empty();
        return shardFor(ICal.summarise(ics));
    }

    /** A property of its own rather than anywhere in the file: the same text inside a
     *  description is somebody writing about a shared entry, not one. */
    private static boolean carriesSharedPointer(String ics) {
        // not String.lines(): android has no such method before api 34, and unfolding is what
        // reads a property that the writer wrapped across continuation lines
        return ICal.unfold(ics).stream().anyMatch(line -> line.startsWith(SHARED_MARKER));
    }

    /**
     * The shard an object belongs in, matching what the web calendar app writes: recurring
     * events live in their own directory, everything else under the UTC year and month of
     * its start, named 1-based and unpadded.
     *
     * Tasks are the exception. A VTODO has no month to be filed under - it may carry no
     * date at all - so it gets its own directory, which is also what keeps it away from
     * the web calendar app: that app only ever reads &lt;year&gt;/&lt;month&gt; and
     * recurring/ by name, so a task never reaches code that would try to draw it as an
     * event.
     *
     * Empty when the object has no readable start and neither recurs nor is a task, which
     * means there is nowhere to put it that a reader would ever look.
     */
    public static Optional<String> shardFor(ICal.Summary summary) {
        if (summary.componentType.filter(TASK_COMPONENT::equals).isPresent())
            return Optional.of(TASKS_DIR);
        if (summary.recurring)
            return Optional.of(RECURRING_DIR);
        return ICal.shard(summary).map(month -> month.getYear() + "/" + month.getMonthValue());
    }

    private static boolean isYear(String name) {
        return name.length() == 4 && name.chars().allMatch(Character::isDigit);
    }
}
