package uk.gov.hmcts.cp.bulkresulting.search;

import java.util.Comparator;
import java.util.Locale;
import java.util.Optional;
import java.util.function.Function;

/**
 * The display order of hearing rows (FR-019): hearings labelled "failed to share" first, as one
 * part ordered by the displayed defendant's sort name, first name, courtroom name, courtroom and
 * hearing id; then the rest, ordered by courtroom name, courtroom, sort name, first name and
 * hearing id. Names compare ignoring case, missing ones last; a blank name counts as missing. Ids
 * compare by their canonical lower-case text, which is their unsigned byte order. Changing the
 * order means changing only this class.
 */
public final class HearingRowOrder {

    private static final Comparator<HearingRow> LABELLED = Comparator
            .comparing(HearingRowOrder::sortName, text())
            .thenComparing(HearingRowOrder::firstName, text())
            .thenComparing(HearingRowOrder::courtRoomName, text())
            .thenComparing(HearingRowOrder::courtRoomId, text())
            .thenComparing(HearingRowOrder::hearingId);

    private static final Comparator<HearingRow> UNLABELLED = Comparator
            .comparing(HearingRowOrder::courtRoomName, text())
            .thenComparing(HearingRowOrder::courtRoomId, text())
            .thenComparing(HearingRowOrder::sortName, text())
            .thenComparing(HearingRowOrder::firstName, text())
            .thenComparing(HearingRowOrder::hearingId);

    /** The display order. */
    public static final Comparator<HearingRow> DISPLAY_ORDER = Comparator
            .comparing((HearingRow row) -> !row.failedToShare())
            .thenComparing((first, second) -> first.failedToShare()
                    ? LABELLED.compare(first, second)
                    : UNLABELLED.compare(first, second));

    private HearingRowOrder() {
    }

    /** The organisation name for an organisation, otherwise the last name. */
    private static String sortName(final HearingRow row) {
        return defendantField(row, ListedDefendant::organisationName)
                .or(() -> defendantField(row, ListedDefendant::lastName))
                .orElse(null);
    }

    private static String firstName(final HearingRow row) {
        return defendantField(row, ListedDefendant::firstName).orElse(null);
    }

    private static String courtRoomName(final HearingRow row) {
        return row.courtRoomName().filter(name -> !name.isBlank()).orElse(null);
    }

    private static String courtRoomId(final HearingRow row) {
        return row.hearing().courtRoomId().map(HearingRowOrder::idText).orElse(null);
    }

    private static String hearingId(final HearingRow row) {
        return idText(row.hearing().hearingId());
    }

    private static String idText(final Object id) {
        return id.toString().toLowerCase(Locale.ROOT);
    }

    private static Optional<String> defendantField(final HearingRow row,
                                                   final Function<ListedDefendant, String> field) {
        return row.displayed().map(DisplayedDefendant::defendant).map(field).filter(value -> !value.isBlank());
    }

    private static Comparator<String> text() {
        return Comparator.nullsLast(String.CASE_INSENSITIVE_ORDER);
    }
}
