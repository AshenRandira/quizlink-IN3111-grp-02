package lk.quizlink.host.integration;

import lk.quizlink.common.protocol.Message;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.function.Predicate;

/**
 * Thread-safe collector for messages arriving on a background thread. {@link #await} removes and
 * returns the first message that matches, leaving the others in place, so tests do not depend on
 * the arrival order of unrelated messages (for example ANSWER_RESULT versus LEADERBOARD).
 */
final class MessageInbox {

    private final List<Message> messages = new ArrayList<>();

    synchronized void add(Message message) {
        messages.add(message);
        notifyAll();
    }

    synchronized Message await(Predicate<Message> matcher, Duration timeout, String description)
            throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (true) {
            Iterator<Message> iterator = messages.iterator();
            while (iterator.hasNext()) {
                Message message = iterator.next();
                if (matcher.test(message)) {
                    iterator.remove();
                    return message;
                }
            }
            long remainingMs = (deadline - System.nanoTime()) / 1_000_000;
            if (remainingMs <= 0) {
                throw new AssertionError("Timed out after " + timeout.toMillis() + " ms waiting for "
                        + description + ". Received so far: " + messages);
            }
            wait(remainingMs);
        }
    }
}
