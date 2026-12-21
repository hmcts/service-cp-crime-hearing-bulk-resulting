package uk.gov.hmcts.cp.bulkresulting.batch;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import uk.gov.hmcts.cp.bulkresulting.pipeline.ReadTargets;

/**
 * The one parser of a row's {@code read_targets} (004 data-model.md: ids only, in hearing's order),
 * shared by 004's row store and 005's applying transaction so that the two readers of the row contract
 * cannot drift apart.
 */
public final class ReadTargetsJson {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private ReadTargetsJson() {
    }

    /**
     * Parses a stored {@code read_targets} value: each case's id and, per defendant, its id, its master
     * defendant id (null when absent) and its offence ids.
     *
     * @param json the stored value, not null
     * @return the targets
     */
    @SuppressWarnings("PMD.AvoidInstantiatingObjectsInLoops")
    public static ReadTargets parse(final String json) {
        final List<ReadTargets.CaseTargets> cases = new ArrayList<>();
        for (final JsonNode caseNode : MAPPER.readTree(json)) {
            final List<ReadTargets.DefendantTargets> defendants = new ArrayList<>();
            for (final JsonNode defendant : caseNode.path("defendants")) {
                final List<UUID> offences = new ArrayList<>();
                defendant.path("offenceIds").forEach(offence -> offences.add(UUID.fromString(offence.asString())));
                final JsonNode master = defendant.path("masterDefendantId");
                defendants.add(new ReadTargets.DefendantTargets(
                        UUID.fromString(defendant.path("defendantId").asString()),
                        master.isString() ? UUID.fromString(master.asString()) : null, offences));
            }
            cases.add(new ReadTargets.CaseTargets(UUID.fromString(caseNode.path("caseId").asString()), defendants));
        }
        return new ReadTargets(cases);
    }
}
