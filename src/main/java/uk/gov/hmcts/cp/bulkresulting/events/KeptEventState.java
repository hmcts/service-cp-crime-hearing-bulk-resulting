package uk.gov.hmcts.cp.bulkresulting.events;

/** A kept event's state (005 data-model, Kept-event states). */
public enum KeptEventState {
    /** Waiting to be applied. */
    RECEIVED,
    /** Applied, with or without a change. Final. */
    APPLIED,
    /** Not applicable. Final; logged once at WARN. */
    ERROR
}
