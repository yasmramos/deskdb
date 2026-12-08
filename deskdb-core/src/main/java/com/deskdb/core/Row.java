package com.deskdb.core;

import java.util.*;
import java.util.function.Predicate;

/**
 * Representa una fila de datos en una tabla.
 */
public class Row {
    private final long rowId;
    private final Map<String, Object> values;

    public Row(long rowId) {
        this.rowId = rowId;
        this.values = new LinkedHashMap<>();
    }

    public Row(long rowId, Map<String, Object> values) {
        this.rowId = rowId;
        this.values = new LinkedHashMap<>(values);
    }

    public long getRowId() {
        return rowId;
    }

    public Object get(String column) {
        return values.get(column);
    }

    public void set(String column, Object value) {
        values.put(column, value);
    }

    public Map<String, Object> getValues() {
        return new LinkedHashMap<>(values);
    }

    public Set<String> getColumns() {
        return values.keySet();
    }

    /**
     * Returns a FieldCondition builder for lambda-based predicates.
     * This enables fluent API syntax like: row -> row.field("age").gt(30)
     * 
     * @param fieldName the field name to build condition on
     * @return FieldCondition builder for this field that evaluates against this Row
     */
    public LambdaFieldCondition field(String fieldName) {
        // Create a FieldCondition that evaluates directly against this Row's values
        return new LambdaFieldCondition(this, fieldName);
    }

    /**
     * Special FieldCondition implementation that evaluates filters directly against a Row.
     * Used for lambda predicate evaluation in where() clauses.
     * Accumulates all conditions and evaluates them together.
     * Implements Predicate<Row> for direct use in lambda expressions.
     */
    public class LambdaFieldCondition implements Predicate<com.deskdb.core.Row> {
        protected final Row row;
        protected final String fieldName;
        private final Expression expression;
        private boolean pendingOr;

        public LambdaFieldCondition(Row row, String fieldName) {
            this(row, fieldName, new Expression(), false);
        }

        protected LambdaFieldCondition(Row row, String fieldName, Expression expression, boolean pendingOr) {
            this.row = row;
            this.fieldName = fieldName;
            this.expression = expression;
            this.pendingOr = pendingOr;
        }

        public String getFieldName() {
            return fieldName;
        }

        private LambdaFieldCondition add(Filter filter) {
            expression.add(filter, pendingOr);
            pendingOr = false;
            return this;
        }

        public LambdaFieldCondition eq(Object value) {
            return add(new Filter(fieldName, Filter.Operator.EQ, value));
        }

        public LambdaFieldCondition ne(Object value) {
            return add(new Filter(fieldName, Filter.Operator.NE, value));
        }

        public LambdaFieldCondition gt(Object value) {
            return add(new Filter(fieldName, Filter.Operator.GT, value));
        }

        public LambdaFieldCondition gte(Object value) {
            return add(new Filter(fieldName, Filter.Operator.GTE, value));
        }

        public LambdaFieldCondition lt(Object value) {
            return add(new Filter(fieldName, Filter.Operator.LT, value));
        }

        public LambdaFieldCondition lte(Object value) {
            return add(new Filter(fieldName, Filter.Operator.LTE, value));
        }

        public LambdaFieldCondition between(Object from, Object to) {
            return add(new Filter(fieldName, Filter.Operator.BETWEEN, from, to));
        }

        public LambdaFieldCondition like(String pattern) {
            return add(new Filter(fieldName, Filter.Operator.LIKE, pattern));
        }

        public LambdaFieldCondition in(Object... values) {
            return add(new Filter(fieldName, Filter.Operator.IN, Arrays.asList(values)));
        }

        public LambdaFieldCondition in(Collection<?> values) {
            return add(new Filter(fieldName, Filter.Operator.IN, new ArrayList<>(values)));
        }

        public LambdaFieldCondition isNull() {
            return add(new Filter(fieldName, Filter.Operator.IS_NULL, null));
        }

        public LambdaFieldCondition isNotNull() {
            return add(new Filter(fieldName, Filter.Operator.IS_NOT_NULL, null));
        }

        /**
         * Returns the boolean result of the accumulated conditions.
         * This allows LambdaFieldCondition to be used as a Predicate<Row>.
         * @return true if the accumulated expression matches the row
         */
        @Override
        public boolean test(com.deskdb.core.Row ignored) {
            return getValue();
        }

        public boolean getValue() {
            Filter filter = expression.toFilter();
            return filter == null || filter.apply(row);
        }

        /**
         * Converts this condition to a boolean predicate for use in lambda expressions.
         * @return true if the accumulated expression matches the row
         */
        public boolean test() {
            return getValue();
        }

        /**
         * Internal method to check if any condition has failed.
         * Used by Filter.matches() to determine if the lambda predicate passed.
         */
        public boolean hasFailed() {
            return !getValue();
        }

        /**
         * Starts a new condition on another field, joined with AND.
         */
        public LambdaFieldCondition and(String fieldName) {
            return new LambdaFieldCondition(row, fieldName, expression, false);
        }

        /**
         * Starts a new condition on another field, joined with OR.
         */
        public LambdaFieldCondition or(String fieldName) {
            return new LambdaFieldCondition(row, fieldName, expression, true);
        }

        /**
         * AND operator on the same field: the next condition joins the current
         * AND group.
         */
        public LambdaFieldCondition and() {
            pendingOr = false;
            return this;
        }

        /**
         * OR operator on the same field: the next condition starts a new OR group.
         */
        public LambdaFieldCondition or() {
            pendingOr = true;
            return this;
        }

        @SuppressWarnings("unchecked")
        protected boolean isGreaterThan(Object a, Object b) {
            if (a instanceof Comparable && b instanceof Comparable) {
                try {
                    return ((Comparable<Object>) a).compareTo(b) > 0;
                } catch (ClassCastException e) {
                    return false;
                }
            }
            return false;
        }

        @SuppressWarnings("unchecked")
        protected boolean isGreaterThanOrEqual(Object a, Object b) {
            if (a instanceof Comparable && b instanceof Comparable) {
                try {
                    return ((Comparable<Object>) a).compareTo(b) >= 0;
                } catch (ClassCastException e) {
                    return false;
                }
            }
            return false;
        }

        @SuppressWarnings("unchecked")
        protected boolean isLessThan(Object a, Object b) {
            if (a instanceof Comparable && b instanceof Comparable) {
                try {
                    return ((Comparable<Object>) a).compareTo(b) < 0;
                } catch (ClassCastException e) {
                    return false;
                }
            }
            return false;
        }

        @SuppressWarnings("unchecked")
        protected boolean isLessThanOrEqual(Object a, Object b) {
            if (a instanceof Comparable && b instanceof Comparable) {
                try {
                    return ((Comparable<Object>) a).compareTo(b) <= 0;
                } catch (ClassCastException e) {
                    return false;
                }
            }
            return false;
        }
    }

    /**
     * Builds an AND-grouped / OR-joined filter tree so that AND binds tighter
     * than OR (SQL precedence). Every condition in one fluent chain shares the
     * same instance.
     */
    private static final class Expression {
        private final List<List<Filter>> groups = new ArrayList<>();
        private List<Filter> current;

        void add(Filter filter, boolean startNewOrGroup) {
            if (startNewOrGroup || current == null) {
                current = new ArrayList<>();
                groups.add(current);
            }
            current.add(filter);
        }

        Filter toFilter() {
            if (groups.isEmpty()) {
                return null;
            }
            List<Filter> children = new ArrayList<>();
            for (List<Filter> group : groups) {
                if (group.size() == 1) {
                    children.add(group.get(0));
                } else {
                    children.add(new Filter(Filter.LogicalOperator.AND,
                            group.toArray(new Filter[0])));
                }
            }
            if (children.size() == 1) {
                return children.get(0);
            }
            return new Filter(Filter.LogicalOperator.OR, children.toArray(new Filter[0]));
        }
    }

    /**
     * Wrapper around Row that tracks if any LambdaFieldCondition has failed.
     * Uses delegation to avoid copying data, improving performance and reducing GC pressure.
     */
    public static class TrackingRow extends Row {
        private final Row delegate;
        private boolean hasFailed = false;
        
        public TrackingRow(Row wrapped) {
            super(wrapped.getRowId(), Collections.emptyMap()); // No data copy
            this.delegate = wrapped;
        }
        
        @Override
        public Object get(String column) {
            return delegate.get(column); // Delegate, don't copy
        }
        
        @Override
        public Map<String, Object> getValues() {
            return delegate.getValues(); // Delegate, don't copy
        }
        
        @Override
        public Set<String> getColumns() {
            return delegate.getColumns(); // Delegate, don't copy
        }
        
        @Override
        public LambdaFieldCondition field(String fieldName) {
            LambdaFieldCondition condition = new LambdaFieldCondition(this, fieldName);
            // Override the condition to track failures in this TrackingRow
            return new TrackingLambdaFieldCondition(this, fieldName, condition);
        }
        
        public boolean hasFailed() {
            return hasFailed;
        }
        
        public void setFailed() {
            this.hasFailed = true;
        }
        
        /**
         * Wrapper around LambdaFieldCondition that reports failures to the TrackingRow.
         */
        private class TrackingLambdaFieldCondition extends LambdaFieldCondition {
            public TrackingLambdaFieldCondition(TrackingRow row, String fieldName, LambdaFieldCondition wrapped) {
                super(row, fieldName);
            }
            
            @Override
            public TrackingLambdaFieldCondition eq(Object value) {
                Object fieldValue = getFieldValue(fieldName);
                if (value == null ? fieldValue != null : !value.equals(fieldValue)) {
                    TrackingRow.this.setFailed();
                }
                return this;
            }
            
            @Override
            public TrackingLambdaFieldCondition ne(Object value) {
                Object fieldValue = getFieldValue(fieldName);
                if (value == null ? fieldValue == null : value.equals(fieldValue)) {
                    TrackingRow.this.setFailed();
                }
                return this;
            }
            
            @Override
            public TrackingLambdaFieldCondition gt(Object value) {
                Object fieldValue = getFieldValue(fieldName);
                if (fieldValue == null || !isGreaterThan(fieldValue, value)) {
                    TrackingRow.this.setFailed();
                }
                return this;
            }
            
            @Override
            public TrackingLambdaFieldCondition gte(Object value) {
                Object fieldValue = getFieldValue(fieldName);
                if (fieldValue == null || !isGreaterThanOrEqual(fieldValue, value)) {
                    TrackingRow.this.setFailed();
                }
                return this;
            }
            
            @Override
            public TrackingLambdaFieldCondition lt(Object value) {
                Object fieldValue = getFieldValue(fieldName);
                if (fieldValue == null || !isLessThan(fieldValue, value)) {
                    TrackingRow.this.setFailed();
                }
                return this;
            }
            
            @Override
            public TrackingLambdaFieldCondition lte(Object value) {
                Object fieldValue = getFieldValue(fieldName);
                if (fieldValue == null || !isLessThanOrEqual(fieldValue, value)) {
                    TrackingRow.this.setFailed();
                }
                return this;
            }
            
            @Override
            public TrackingLambdaFieldCondition between(Object from, Object to) {
                Object fieldValue = getFieldValue(fieldName);
                if (fieldValue == null || !isGreaterThanOrEqual(fieldValue, from) || !isLessThanOrEqual(fieldValue, to)) {
                    TrackingRow.this.setFailed();
                }
                return this;
            }
            
            @Override
            public TrackingLambdaFieldCondition and(String fieldName) {
                TrackingLambdaFieldCondition newCond = new TrackingLambdaFieldCondition(TrackingRow.this, fieldName, null);
                // Preserve failure state from parent condition
                if (TrackingRow.this.hasFailed()) {
                    TrackingRow.this.setFailed();
                }
                return newCond;
            }
            
            private Object getFieldValue(String fieldName) {
                return TrackingRow.this.get(fieldName);
            }
        }
    }
    
    @Override
    public String toString() {
        return "Row{id=" + rowId + ", values=" + values + "}";
    }
}
