package uk.gov.hmcts.cp.bulkresulting.cp;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import uk.gov.hmcts.cp.bulkresulting.search.CandidateHearing;
import uk.gov.hmcts.cp.bulkresulting.search.ListedCase;
import uk.gov.hmcts.cp.bulkresulting.search.ListedDefendant;
import uk.gov.hmcts.cp.bulkresulting.search.ListedOffence;
import uk.gov.hmcts.cp.bulkresulting.search.port.CallerContext;
import uk.gov.hmcts.cp.bulkresulting.search.port.CandidateSource;
import uk.gov.hmcts.cp.bulkresulting.search.port.CpDependencyException;
import uk.gov.hmcts.cp.bulkresulting.search.port.ListingQuery;
import uk.gov.hmcts.cp.bulkresulting.search.port.ListingResult;
import uk.gov.hmcts.cp.bulkresulting.submit.ListedHearings;
import uk.gov.hmcts.cp.bulkresulting.submit.port.BulkListings;

/**
 * Listing's range search ({@code listing.range.search.hearings}) for allocated magistrates'
 * hearings by OU code and business type. With a business type, listing answers from the court
 * scheduler: one entry per hearing day, its {@code hearingDays} cut to that day, with
 * {@code hearingDayCount} set. All matches come back in one page ({@code useMaxPageSize=true}),
 * up to listing's configured maximum; {@code results} is the full count and is required, and
 * {@code pageCount}, when present, must be a whole number. An answer with no body, no whole-number
 * {@code results}, a {@code pageCount} that is not a whole number, or a negative count is a bad
 * response (502). A bad body arrives on a 2xx answer whose exact code the HTTP client does not
 * pass on, so such a failure is reported with status 200.
 *
 * <p>For the submit (003 consumed read 5), {@link #listed} reads every {@code hearings[].id} of one
 * business type, with or without a hearing day, and no courtroom or session: {@code results} and
 * {@code pageCount} must be whole numbers and each entry must carry a UUID {@code id}, or the answer
 * is a bad response (502); the answer is truncated exactly when {@code pageCount} is above 1.</p>
 */
public class ListingClient implements CandidateSource, BulkListings {

    /** Short name used in logs and errors. */
    public static final String DEPENDENCY = "listing";
    private static final Logger LOGGER = LoggerFactory.getLogger(ListingClient.class);
    private static final String PATH = "/listing-query-api/query/api/rest/listing/hearings/range-search";
    private static final String ACCEPT = "application/vnd.listing.search.hearings+json";
    private static final int HTTP_OK = 200;

    private final CpHttpClient http;

    /**
     * Creates the client.
     *
     * @param http the Common Platform HTTP client
     */
    public ListingClient(final CpHttpClient http) {
        this.http = http;
    }

    /**
     * Runs one range search.
     *
     * @param query  the search
     * @param caller the calling user
     * @return the matches
     */
    @Override
    public ListingResult rangeSearch(final ListingQuery query, final CallerContext caller) {
        final Map<String, Object> params = new LinkedHashMap<>();
        params.put("allocated", true);
        params.put("jurisdictionType", "MAGISTRATES");
        params.put("ouCode", query.ouCode());
        params.put("startDate", query.hearingDate().toString());
        params.put("endDate", query.hearingDate().toString());
        params.put("courtRoomId", query.courtRoomId().orElse(null));
        params.put("courtSession", query.courtSession().orElse(null));
        params.put("businessType", query.businessType());
        params.put("useMaxPageSize", true);
        return http.getJson(DEPENDENCY, http.uri(PATH, params), ACCEPT, caller)
                .map(ListingClient::toResult)
                .orElseThrow(() -> badResponse("listing answered with no body"));
    }

    /**
     * Lists every hearing of one business type for the submit (003 consumed read 5).
     *
     * @param ouCode       the court's OU code
     * @param date         the hearing date
     * @param businessType the business type
     * @param caller       the submitter
     * @return the hearing ids and whether the answer was truncated
     */
    @Override
    public ListedHearings listed(final String ouCode, final LocalDate date, final String businessType,
                                 final CallerContext caller) {
        final Map<String, Object> params = new LinkedHashMap<>();
        params.put("allocated", true);
        params.put("jurisdictionType", "MAGISTRATES");
        params.put("ouCode", ouCode);
        params.put("startDate", date.toString());
        params.put("endDate", date.toString());
        params.put("businessType", businessType);
        params.put("useMaxPageSize", true);
        return http.getJson(DEPENDENCY, http.uri(PATH, params), ACCEPT, caller)
                .map(ListingClient::toListed)
                .orElseThrow(() -> badResponse("listing answered with no body"));
    }

    /**
     * Every {@code hearings[].id}; truncated exactly when {@code pageCount} is above 1. Listing's
     * {@code results} may exceed the entries returned (it drops hearings the user may not view after
     * paging), which is not truncation, so it is checked but not compared.
     */
    private static ListedHearings toListed(final JsonNode body) {
        if (!body.isObject()) {
            throw badResponse("listing answered with a body that is not an object");
        }
        if (!isWholeNumber(body.get("results")) || !isWholeNumber(body.get("pageCount"))) {
            throw badResponse("listing answered without whole-number results and page count");
        }
        final JsonNode hearings = body.get("hearings");
        if (hearings != null && !hearings.isNull() && !hearings.isArray()) {
            throw badResponse("listing answered with hearings that are not an array");
        }
        final Set<UUID> ids = new HashSet<>();
        for (final JsonNode hearing : JsonFields.array(body, "hearings")) {
            ids.add(JsonFields.uuid(hearing, "id")
                    .orElseThrow(() -> badResponse("listing answered with a hearing without a valid id")));
        }
        return new ListedHearings(ids, body.get("pageCount").asLong() > 1);
    }

    /** A whole number of zero or more; a negative count is a bad response (502), as the class says. */
    private static boolean isWholeNumber(final JsonNode value) {
        return value != null && value.isIntegralNumber() && value.canConvertToLong() && value.asLong() >= 0;
    }

    private static CpDependencyException badResponse(final String message) {
        return new CpDependencyException(DEPENDENCY, CpDependencyException.Kind.BAD_RESPONSE, HTTP_OK, message);
    }

    private static ListingResult toResult(final JsonNode body) {
        final JsonNode results = body.get("results");
        if (results == null || !results.isIntegralNumber() || !results.canConvertToLong()
                || results.asLong() < 0) {
            throw badResponse("listing answered with no whole-number results total of zero or more");
        }
        final JsonNode pageCount = body.get("pageCount");
        final Optional<Integer> pages;
        if (pageCount == null || pageCount.isNull()) {
            pages = Optional.empty();
        } else if (pageCount.isIntegralNumber() && pageCount.canConvertToInt() && pageCount.asInt() >= 0) {
            pages = Optional.of(pageCount.asInt());
        } else {
            throw badResponse("listing answered with a page count that is not a whole number of zero or more");
        }
        final List<CandidateHearing> hearings = new ArrayList<>();
        int skipped = 0;
        for (final JsonNode hearing : JsonFields.array(body, "hearings")) {
            final Optional<CandidateHearing> candidate = toCandidate(hearing);
            if (candidate.isPresent()) {
                hearings.add(candidate.get());
            } else {
                skipped++;
            }
        }
        if (skipped > 0) {
            LOGGER.warn("Skipped {} listing hearing(s) with no id or no hearing day", skipped);
        }
        return new ListingResult(results.asLong(), pages, hearings);
    }

    private static Optional<CandidateHearing> toCandidate(final JsonNode hearing) {
        final Optional<UUID> hearingId = JsonFields.uuid(hearing, "id");
        final Optional<JsonNode> day = JsonFields.array(hearing, "hearingDays").stream().findFirst();
        return hearingId.flatMap(id -> day.flatMap(hearingDay -> JsonFields.date(hearingDay, "hearingDate")
                .map(date -> new CandidateHearing(id, date,
                        JsonFields.uuid(hearingDay, "courtRoomId").or(() -> JsonFields.uuid(hearing, "courtRoomId")),
                        JsonFields.text(hearing.get("type"), "description").orElse(null),
                        dayCount(hearing),
                        cases(hearing)))));
    }

    private static Optional<Long> dayCount(final JsonNode hearing) {
        final JsonNode count = hearing.get("hearingDayCount");
        return count != null && count.isNumber() ? Optional.of(count.asLong()) : Optional.empty();
    }

    private static List<ListedCase> cases(final JsonNode hearing) {
        final List<ListedCase> cases = new ArrayList<>();
        for (final JsonNode listedCase : JsonFields.array(hearing, "listedCases")) {
            JsonFields.uuid(listedCase, "id").ifPresent(caseId -> cases.add(new ListedCase(caseId,
                    JsonFields.text(listedCase.get("caseIdentifier"), "caseReference").orElse(null),
                    defendants(listedCase))));
        }
        return cases;
    }

    private static List<ListedDefendant> defendants(final JsonNode listedCase) {
        final List<ListedDefendant> defendants = new ArrayList<>();
        for (final JsonNode defendant : JsonFields.array(listedCase, "defendants")) {
            JsonFields.uuid(defendant, "id").ifPresent(id -> defendants.add(new ListedDefendant(id,
                    JsonFields.text(defendant, "firstName").orElse(null),
                    JsonFields.text(defendant, "lastName").orElse(null),
                    JsonFields.text(defendant, "organisationName").orElse(null),
                    JsonFields.date(defendant, "dateOfBirth").orElse(null),
                    offences(defendant))));
        }
        return defendants;
    }

    private static List<ListedOffence> offences(final JsonNode defendant) {
        final List<ListedOffence> offences = new ArrayList<>();
        for (final JsonNode offence : JsonFields.array(defendant, "offences")) {
            JsonFields.uuid(offence, "id").ifPresent(id -> offences.add(new ListedOffence(id,
                    JsonFields.text(offence, "offenceCode").orElse(null),
                    JsonFields.text(offence.get("statementOfOffence"), "title").orElse(null))));
        }
        return offences;
    }
}
