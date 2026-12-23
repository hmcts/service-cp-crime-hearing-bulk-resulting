/**
 * The template checks' ports: reference data's result definitions on the hearing date and its notepad
 * definitions, read as the submitter. Adapters in {@code cp} implement them; the template checks never
 * depend on an adapter. May depend on {@code template}, {@code submit} and {@code search.port} (the
 * caller and the dependency failure).
 */
package uk.gov.hmcts.cp.bulkresulting.template.port;
