package peergos.shared;

import peergos.shared.storage.*;
import peergos.shared.user.*;
import peergos.shared.util.*;

import java.io.*;
import java.net.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.*;

/** Whether the server can be reached, as the calls made to it find out, and who answers them meanwhile.
 *
 *  There: calls go to the server. One that fails unanswered, or has no answer after SLOW_MILLIS, has the
 *         server asked whether it is there.
 *  Quiet: asked, it has said nothing for WAIT_MILLIS. Calls still go to it, but one that this device can
 *         answer waits QUIET_MILLIS only; what only the server can answer waits on.
 *  Gone:  it said no, refused a connection, or said nothing for CHECK_MILLIS. Calls ask it again, one
 *         question at a time, each given AGAIN_MILLIS; a call waits WAIT_MILLIS at most for a yes and is
 *         otherwise answered by this device.
 *  A yes makes it there again, however late it comes. A page (onlyRefused) leaves there only when refused.
 */
public class OnlineState {
    /** How long the server has to say it is there: as long as for any call, so one that is only slow isn't taken for gone */
    private static final int CHECK_MILLIS = HttpPoster.DEFAULT_TIMEOUT_MILLIS;
    /** The same while it is gone. Shorter, so that it is asked again sooner: a question put before it came back
     *  is never answered */
    private static final int AGAIN_MILLIS = 5_000;
    /** How long a read waits to hear that the server is there, before it uses what this device has */
    private static final int WAIT_MILLIS = 2_000;
    /** How long a call goes unanswered before the server is asked whether it is there at all */
    private static final int SLOW_MILLIS = 3_000;
    /** The same while the server hasn't answered that yet, so signing in doesn't wait at each step */
    private static final int QUIET_MILLIS = 500;
    private static final ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1);

    private final AtomicBoolean testedState = new AtomicBoolean(true);
    private final Supplier<CompletableFuture<Boolean>> updater;
    private final boolean onlyRefused;
    /** The last question's answer, or no at its time limit; and the same, or no after WAIT_MILLIS already */
    private CompletableFuture<Boolean> check = Futures.of(true);
    private CompletableFuture<Boolean> checkSoon = Futures.of(true);

    public OnlineState(Supplier<CompletableFuture<Boolean>> updater) {
        this(updater, false);
    }

    /** @param onlyRefused whether only a refused connection means that the server is gone. That is for a page: in the
     *                     apps the server on this device finds out about the rest, and elsewhere a kept sign-in that
     *                     fails goes back to the form, not on to reads that are tried again for minutes.
     */
    public OnlineState(Supplier<CompletableFuture<Boolean>> updater, boolean onlyRefused) {
        this.updater = updater;
        this.onlyRefused = onlyRefused;
    }

    public boolean isOnline() {
        return testedState.get();
    }

    /** What the server says, or what this device has while the server can't be reached. A call to a server that has
     *  gone needn't run to its time limit for that, which several in a row made minutes. With nothing on this device,
     *  device has to fail: only the server can say that there is nothing.
     */
    public <V> CompletableFuture<V> orElse(Supplier<CompletableFuture<V>> server, Supplier<CompletableFuture<V>> device) {
        if (! isOnline())
            return checkSoon().thenCompose(there -> there ? orElse(server, device) : device.get());
        CompletableFuture<V> res = Futures.asyncExceptionally(server,
                t -> isUnreachable(t).thenCompose(gone -> gone ? device.get() : Futures.errored(t)));
        if (onlyRefused)
            return res;
        after(isQuiet() ? QUIET_MILLIS : SLOW_MILLIS, () -> {
            if (! res.isDone())
                checkSoon().thenAccept(there -> {
                    if (! there)
                        device.get().thenAccept(res::complete);
                });
        });
        return res;
    }

    /** What device answers when it doesn't have what was asked for: that the server couldn't be reached, in the
     *  words RetryStorage.isOffline and the page go by, as only the server can say that there is nothing */
    public static <V> CompletableFuture<V> notHere() {
        return Futures.errored(new ConnectException("Failed to connect to the server"));
    }

    /** Runs work on the common pool, not on the timer's one thread: whoever waits for a future that work completes
     *  goes on inside it, and may block there until the next timer fires */
    private static void after(int millis, Runnable work) {
        executor.schedule(() -> {
            ForkJoinPool.commonPool().execute(work);
            return true;
        }, millis, TimeUnit.MILLISECONDS);
    }

    /** Asks the server whether it is there, once for all who want to know meanwhile */
    public synchronized CompletableFuture<Boolean> check() {
        if (! check.isDone())
            return check;
        CompletableFuture<Boolean> res = new CompletableFuture<>();
        CompletableFuture<Boolean> soon = new CompletableFuture<>();
        check = res;
        checkSoon = soon;
        after(WAIT_MILLIS, () -> soon.complete(false));
        after(isOnline() ? CHECK_MILLIS : AGAIN_MILLIS, () -> answered(false, res, soon));
        updater.get().thenAccept(up -> answered(up, res, soon));
        return res;
    }

    private void answered(boolean up, CompletableFuture<Boolean> res, CompletableFuture<Boolean> soon) {
        if (up || ! res.isDone()) // a yes counts however late it is
            testedState.set(up);
        soon.complete(up);
        res.complete(up);
    }

    /** As check(), for a caller that can't wait for it: no, once WAIT_MILLIS have gone by without an answer */
    private synchronized CompletableFuture<Boolean> checkSoon() {
        check();
        return checkSoon;
    }

    /** Whether the server has been asked and has said nothing for WAIT_MILLIS, with its time limit still to come */
    private synchronized boolean isQuiet() {
        return checkSoon.isDone() && ! check.isDone();
    }

    /** Whether a call failed because the server can't be reached. A refused connection says so itself. A timeout, a
     *  dropped connection or a gateway's 502 to 504 can also be one bad moment, so then the server is asked. The java
     *  clients report other errors in the same way, and for those it says that it is there.
     */
    public CompletableFuture<Boolean> isUnreachable(Throwable t) {
        if (RetryStorage.isOffline(t)) {
            testedState.set(false);
            return Futures.of(true);
        }
        if (onlyRefused)
            return Futures.of(false);
        Throwable cause = Exceptions.getRootCause(t);
        // the posters report a 502 to 504 as a RateLimitException
        boolean unanswered = cause instanceof IOException || cause instanceof RateLimitException;
        return unanswered ? check().thenApply(up -> ! up) : Futures.of(false);
    }
}
