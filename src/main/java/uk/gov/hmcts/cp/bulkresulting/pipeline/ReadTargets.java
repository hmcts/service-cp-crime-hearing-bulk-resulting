package uk.gov.hmcts.cp.bulkresulting.pipeline;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * The ids the read step recorded (FR-019), in hearing's order: cases, their defendants and offences.
 *
 * @param cases the cases
 */
public record ReadTargets(List<CaseTargets> cases) {

    /**
     * Copies the list.
     *
     * @param cases the cases
     */
    public ReadTargets {
        cases = List.copyOf(cases);
    }

    /**
     * Each defendant id once, in the order read: cases, then defendants (FR-029, User Story 2
     * scenario 4: a defendant under two cases is sent one attendance).
     *
     * @return the distinct defendant ids
     */
    public List<UUID> distinctDefendantIds() {
        final Set<UUID> ids = new LinkedHashSet<>();
        cases.forEach(caseTargets -> caseTargets.defendants().forEach(defendant -> ids.add(defendant.defendantId())));
        return List.copyOf(ids);
    }

    /**
     * Every offence id read, once.
     *
     * @return the offence ids
     */
    public Set<UUID> offenceIds() {
        final Set<UUID> ids = new LinkedHashSet<>();
        cases.forEach(caseTargets -> caseTargets.defendants()
                .forEach(defendant -> ids.addAll(defendant.offenceIds())));
        return Set.copyOf(ids);
    }

    /**
     * One case.
     *
     * @param caseId     the case
     * @param defendants its defendants, in hearing's order
     */
    public record CaseTargets(UUID caseId, List<DefendantTargets> defendants) {

        /**
         * Copies the list.
         *
         * @param caseId     the case
         * @param defendants the defendants
         */
        public CaseTargets {
            defendants = List.copyOf(defendants);
        }
    }

    /**
     * One defendant.
     *
     * @param defendantId       the defendant
     * @param masterDefendantId the master defendant, if any
     * @param offenceIds        its offences, in hearing's order
     */
    public record DefendantTargets(UUID defendantId, UUID masterDefendantId, List<UUID> offenceIds) {

        /**
         * Copies the list.
         *
         * @param defendantId       the defendant
         * @param masterDefendantId the master defendant
         * @param offenceIds        the offences
         */
        public DefendantTargets {
            offenceIds = List.copyOf(offenceIds);
        }
    }
}
