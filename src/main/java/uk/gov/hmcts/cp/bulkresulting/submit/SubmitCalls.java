package uk.gov.hmcts.cp.bulkresulting.submit;

import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The reads one submit asks of each Common Platform dependency, counted as each is asked (a held
 * answer, such as the bulk business types, counted as asked). Safe to count from parallel reads.
 */
public final class SubmitCalls {

    /** usersgroups: the submitter's profile. */
    public static final String USERSGROUPS = "usersgroups";
    /** Reference data: organisation unit, bulk business types, result definitions and notepad. */
    public static final String REFERENCE_DATA = "referencedata";
    /** hearing: each hearing. */
    public static final String HEARING = "hearing";
    /** listing: the range search per bulk business type. */
    public static final String LISTING = "listing";

    private final Map<String, AtomicInteger> tally = new ConcurrentHashMap<>();

    /**
     * Counts one read asked of a dependency.
     *
     * @param dependency the dependency's name
     */
    public void count(final String dependency) {
        tally.computeIfAbsent(dependency, name -> new AtomicInteger()).incrementAndGet();
    }

    /**
     * The counts so far.
     *
     * @return each dependency asked, in name order, with its count
     */
    public Map<String, Integer> counts() {
        final Map<String, Integer> copy = new TreeMap<>();
        tally.forEach((dependency, count) -> copy.put(dependency, count.get()));
        return copy;
    }
}
