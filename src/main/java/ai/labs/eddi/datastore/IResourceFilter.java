/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore;

import java.util.Collection;
import java.util.List;

/**
 * The field filters {@link IResourceStorage#findResources} takes, for listing
 * resources by field on top of the id-addressed reads {@link IResourceStore}
 * provides.
 * <p>
 * A caller passes {@link QueryFilters} groups. Filters inside a group combine
 * under that group's {@link QueryFilters.ConnectingType} (AND or OR); the
 * groups themselves are always combined with AND, so a group's connector never
 * affects how it joins the other groups.
 * <p>
 * Only a namespace for the filter types now: its {@code readResources} method
 * had a single, MongoDB-only implementation that nothing called any more.
 */
public interface IResourceFilter {

    /** The field name an {@link IdIn} filter is recorded under. */
    String ID_FIELD = "_id";

    class QueryFilters {
        public enum ConnectingType {
            AND, OR
        }

        private ConnectingType connectingType;
        private List<QueryFilter> queryFilters;

        public QueryFilters(List<QueryFilter> queryFilters) {
            this(ConnectingType.AND, queryFilters);
        }

        public QueryFilters(ConnectingType connectingType, List<QueryFilter> queryFilters) {
            this.connectingType = connectingType;
            this.queryFilters = queryFilters;
        }

        public ConnectingType getConnectingType() {
            return connectingType;
        }

        public List<QueryFilter> getQueryFilters() {
            return queryFilters;
        }
    }

    /**
     * A filter value that matches when the field does <em>not</em> match
     * {@code pattern}.
     * <p>
     * A plain {@code String} filter is a regular expression on both backends, and
     * neither regex dialect they share can express a negation — POSIX ERE, which
     * PostgreSQL uses, has no lookahead. So "everything except X" needs its own
     * value type, which each backend renders as its native negation.
     * <p>
     * A document that does not carry the field at all <em>matches</em>: absent is
     * "not X". Both backends are written to agree on that, because a descriptor
     * without an owner is exactly the row a "not mine" listing must include.
     *
     * @param pattern
     *            a regular expression in the dialect both backends accept — see
     *            {@code Subjects.escapeRegex}
     */
    record NotMatching(String pattern) {
    }

    /**
     * A filter value that matches when the field contains {@code text} as a
     * literal, case-sensitive substring. A document without the field does not
     * match.
     * <p>
     * A search box used to send {@code .*<escaped text>.*} as a regex. That selects
     * the same rows, and costs a regex evaluation per field per row. With this
     * value type each backend uses its cheapest native form: MongoDB an unwrapped
     * escaped regex (the {@code .*} wrapping doubled the time of a selective
     * search), PostgreSQL an escaped {@code LIKE '%…%'}, which is no regex at all,
     * 1.2–1.5× faster than {@code ~} on the same scan, and the form a
     * {@code pg_trgm} index can serve.
     *
     * @param text
     *            the literal text to find; not a pattern
     */
    record Contains(String text) {
    }

    /**
     * As {@link Contains}, ignoring case: the field contains {@code text} as a
     * literal substring, upper and lower case alike. MongoDB renders it as an
     * escaped regex with the {@code i} option, PostgreSQL as an escaped
     * {@code ILIKE '%…%'}. Nothing in {@code text} is a pattern on either backend.
     * A document without the field does not match.
     * <p>
     * Written for a person's search box (the conversation search), where "rome"
     * should find "Trip to Rome"; the descriptor listings keep the case-sensitive
     * {@link Contains}.
     *
     * @param text
     *            the literal text to find; not a pattern
     */
    record ContainsIgnoreCase(String text) {
    }

    /**
     * A filter value that matches when the resource's own id is one of {@code ids}.
     * The {@link QueryFilter}'s field is not consulted: each backend compares its
     * native id — MongoDB's {@code _id} (an {@code ObjectId} for a 24-hex id),
     * PostgreSQL's {@code id} column — so the test is served by the primary key.
     * Build it with {@link QueryFilter#idIn(Collection)}.
     * <p>
     * An id the backend could never have issued (not hex on MongoDB, not a UUID on
     * PostgreSQL) cannot match and is dropped; an empty set matches nothing.
     *
     * @param ids
     *            the ids to admit
     */
    record IdIn(Collection<String> ids) {
        public IdIn {
            ids = List.copyOf(ids);
        }
    }

    /**
     * One condition on one field. A {@code String} filter is a regular expression
     * on both backends; any other value is compared for equality. Use
     * {@link #exact(String, String)} to compare a string for equality instead.
     */
    class QueryFilter {
        private String field;
        private Object filter;
        private boolean exact;

        /**
         * For a {@code filter} written in code. A {@code String} here is a pattern, so
         * never build one from a value that comes from outside (an id, a name): use
         * {@link #exact}, {@link Contains} or {@link ContainsIgnoreCase}.
         */
        public QueryFilter(String field, Object filter) {
            this.field = field;
            this.filter = filter;
        }

        /**
         * The field equals {@code value}, character for character - not a pattern.
         * <p>
         * An escaped, anchored regex is not the same thing: MongoDB's {@code $} also
         * matches before a final newline, so {@code ^name$} selects {@code "name\n"}
         * too. Nor is there one strict end anchor for both backends - MongoDB's is
         * {@code \z}, which PostgreSQL rejects, and PostgreSQL's is {@code \Z}, which
         * MongoDB treats like {@code $}. Equality is exact on both, and can use an
         * index.
         */
        public static QueryFilter exact(String field, String value) {
            QueryFilter queryFilter = new QueryFilter(field, value);
            queryFilter.exact = true;
            return queryFilter;
        }

        /**
         * The resource's id is one of {@code ids} — see {@link IdIn}.
         */
        public static QueryFilter idIn(Collection<String> ids) {
            return new QueryFilter(ID_FIELD, new IdIn(ids));
        }

        public boolean isExact() {
            return exact;
        }

        public String getField() {
            return field;
        }

        public Object getFilter() {
            return filter;
        }
    }
}
