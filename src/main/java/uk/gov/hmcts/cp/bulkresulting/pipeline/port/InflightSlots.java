package uk.gov.hmcts.cp.bulkresulting.pipeline.port;

/**
 * The in-flight slots shared by every instance (004 FR-009, FR-013; plan.md, Slots): slot numbers
 * 1 to the cap. Each instance makes sure, at start-up, that the slots up to its own cap exist; a slot
 * is never deleted, so an instance with a lower cap during a rolling deploy leaves the higher slots to
 * the instances that may take them.
 */
public interface InflightSlots {

    /**
     * Inserts each of the slots 1 to {@code maxHearings} that is missing; never deletes a slot.
     *
     * @param maxHearings this instance's cap, from 1
     * @return the slots inserted
     */
    int ensure(int maxHearings);
}
