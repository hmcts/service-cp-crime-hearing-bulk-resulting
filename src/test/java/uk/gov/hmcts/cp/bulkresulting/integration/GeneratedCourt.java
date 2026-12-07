package uk.gov.hmcts.cp.bulkresulting.integration;

import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;

import com.github.tomakehurst.wiremock.WireMockServer;
import java.util.UUID;
import java.util.stream.IntStream;

/**
 * WireMock stubs for a synthetic court of generated hearings on 1 December 2026: reference data,
 * listing ({@code ENF} every hearing, {@code ENF_AUTO} none) and hearing's share state per
 * courtroom, at priority 1. Hearing n is in courtroom ((n - 1) mod 5) + 1, named "Courtroom 0r",
 * and its displayed defendant's surname is "Name" and (count + 1 - n) in three digits.
 */
final class GeneratedCourt {

    static final int ROOMS = 5;
    private static final String COURTROOMS = "/referencedata-query-api/query/api/rest/referencedata/courtrooms";
    private static final String LISTING = "/listing-query-api/query/api/rest/listing/hearings/range-search";
    private static final String HEARINGS = "/hearing-query-api/query/api/rest/hearing/hearings";

    private final String ouCode;
    private final UUID courtCentreId;

    /**
     * A generated court.
     *
     * @param ouCode        its OU code
     * @param courtCentreId its court centre id
     */
    GeneratedCourt(final String ouCode, final UUID courtCentreId) {
        this.ouCode = ouCode;
        this.courtCentreId = courtCentreId;
    }

    /**
     * Stubs the court with the given number of eligible hearings.
     *
     * @param wireMock the stub server
     * @param count    the hearings
     */
    void stub(final WireMockServer wireMock, final int count) {
        final StringBuilder rooms = new StringBuilder();
        for (int r = 1; r <= ROOMS; r++) {
            rooms.append(r > 1 ? "," : "").append(String.format(
                    "{\"id\":\"%s\",\"courtroomName\":\"Courtroom %02d\"}", room(r), r));
        }
        wireMock.stubFor(get(urlPathEqualTo(COURTROOMS)).withQueryParam("oucode", equalTo(ouCode)).atPriority(1)
                .willReturn(okJson(String.format("{\"organisationunits\":[{\"id\":\"%s\",\"oucode\":\"%s\","
                        + "\"courtrooms\":[%s]}]}", courtCentreId, ouCode, rooms))));

        final StringBuilder hearings = new StringBuilder();
        for (int n = 1; n <= count; n++) {
            hearings.append(n > 1 ? "," : "").append(listedHearing(n, count));
        }
        wireMock.stubFor(get(urlPathEqualTo(LISTING)).withQueryParam("ouCode", equalTo(ouCode))
                .withQueryParam("businessType", equalTo("ENF")).atPriority(1)
                .willReturn(okJson(String.format("{\"results\":%d,\"pageCount\":1,\"hearings\":[%s]}", count,
                        hearings))));
        wireMock.stubFor(get(urlPathEqualTo(LISTING)).withQueryParam("ouCode", equalTo(ouCode))
                .withQueryParam("businessType", equalTo("ENF_AUTO")).atPriority(1)
                .willReturn(okJson("{\"results\":0,\"pageCount\":1,\"hearings\":[]}")));

        for (int r = 1; r <= ROOMS; r++) {
            final int roomNumber = r;
            final String summaries = String.join(",", IntStream.rangeClosed(1, count)
                    .filter(n -> roomNumber(n) == roomNumber)
                    .mapToObj(n -> String.format("{\"id\":\"%s\",\"hasSharedResults\":false,"
                            + "\"hearingDays\":[{\"sittingDay\":\"2026-12-01T10:00:00.000Z\","
                            + "\"courtCentreId\":\"%s\",\"hasSharedResults\":false}],"
                            + "\"courtApplicationSummaries\":[]}", hearing(n), courtCentreId))
                    .toList());
            wireMock.stubFor(get(urlPathEqualTo(HEARINGS))
                    .withQueryParam("courtCentreId", equalTo(courtCentreId.toString()))
                    .withQueryParam("roomId", equalTo(room(r).toString())).atPriority(1)
                    .willReturn(okJson("{\"hearingSummaries\":[" + summaries + "]}")));
        }
    }

    /**
     * Generated hearing n.
     *
     * @param number n, from 1
     * @return its id
     */
    static UUID hearing(final int number) {
        return UUID.fromString(String.format("33333333-3333-4333-8333-2%011d", number));
    }

    private static int roomNumber(final int n) {
        return (n - 1) % ROOMS + 1;
    }

    private static UUID room(final int number) {
        return UUID.fromString(String.format("22222222-2222-4222-8222-0000000098%02d", number));
    }

    private String listedHearing(final int n, final int count) {
        return String.format("{\"id\":\"%s\",\"allocated\":true,\"type\":{\"description\":\"Enforcement\"},"
                        + "\"jurisdictionType\":\"MAGISTRATES\",\"courtCentreId\":\"%s\","
                        + "\"hearingDays\":[{\"hearingDate\":\"2026-12-01\",\"courtCentreId\":\"%s\","
                        + "\"courtRoomId\":\"%s\"}],\"hearingDayCount\":1,"
                        + "\"listedCases\":[{\"id\":\"%s\",\"caseIdentifier\":{\"caseReference\":\"SYN%06d\"},"
                        + "\"defendants\":[{\"id\":\"%s\",\"firstName\":\"Alex\",\"lastName\":\"Name%03d\","
                        + "\"offences\":[]}]}]}",
                hearing(n), courtCentreId, courtCentreId, room(roomNumber(n)),
                UUID.fromString(String.format("44444444-4444-4444-8444-2%011d", n)), n,
                UUID.fromString(String.format("55555555-5555-4555-8555-2%011d", n)), count + 1 - n);
    }
}
