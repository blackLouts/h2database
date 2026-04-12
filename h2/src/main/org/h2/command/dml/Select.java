/*
 * Copyright 2004-2018 H2 Group. Multiple-Licensed under the MPL 2.0,
 * and the EPL 1.0 (http://h2database.com/html/license.html).
 * Initial Developer: H2 Group
 */
package org.h2.command.dml;

import org.h2.api.ErrorCode;
import org.h2.api.Trigger;
import org.h2.command.CommandInterface;
import org.h2.command.Parser;
import org.h2.command.Prepared;
import org.h2.engine.Constants;
import org.h2.engine.Database;
import org.h2.engine.Session;
import org.h2.engine.SysProperties;
import org.h2.expression.*;
import org.h2.index.Cursor;
import org.h2.index.Index;
import org.h2.index.IndexType;
import org.h2.message.DbException;
import org.h2.result.*;
import org.h2.table.*;
import org.h2.util.*;
import org.h2.value.Value;
import org.h2.value.ValueArray;
import org.h2.value.ValueNull;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;

/**
 * This class represents a simple SELECT statement.
 *
 * For each select statement,
 * visibleColumnCount &lt;= distinctColumnCount &lt;= expressionCount.
 * The expression list count could include ORDER BY and GROUP BY expressions
 * that are not in the select list.
 *
 * The call sequence is init(), mapColumns() if it's a subquery, prepare().
 *
 * @author Thomas Mueller
 * @author Joel Turkel (Group sorted query)
 */
public class Select extends Query {

    private static final ThreadLocal<Boolean> OR_TO_UNION_REWRITE_DISABLED = new ThreadLocal<>();
    private static final ThreadLocal<Boolean> OR_TO_UNION_EXECUTION = new ThreadLocal<>();
    private static final ThreadLocal<RewriteDebugStats> OR_TO_UNION_LAST_DEBUG_STATS = new ThreadLocal<>();
    private static final int OR_TO_UNION_MAX_OR_GROUPS = 4;
    private static final int OR_TO_UNION_MAX_EXPANDED_BRANCHES = 16;
    private static final int OR_TO_UNION_MAX_JOIN_FILTERS = 4;
    private static final int OR_TO_UNION_MAX_COMPLEX_BRANCHES_WITHOUT_LIMIT = 8;
    private static final int OR_TO_UNION_MAX_CARRIER_BRANCHES_WITHOUT_LIMIT = 4;
    private static final double OR_TO_UNION_MIN_FLAT_COST_IMPROVEMENT = 0.1d;
    private static final double OR_TO_UNION_MIN_FLAT_COST_IMPROVEMENT_RATIO = 0.01d;
    private static final double OR_TO_UNION_MIN_CARRIER_COST_IMPROVEMENT = 0.5d;
    private static final double OR_TO_UNION_MIN_CARRIER_COST_IMPROVEMENT_RATIO = 0.05d;
    private static final String OR_TO_UNION_OUTER_ALIAS = "__ORU";
    private static final String OR_TO_UNION_COL_PREFIX = "__ORU_C";

    /**
     * The main (top) table filter.
     */
    TableFilter topTableFilter;

    private final ArrayList<TableFilter> filters = New.arrayList();
    private final ArrayList<TableFilter> topFilters = New.arrayList();

    /**
     * The column list, including synthetic columns (columns not shown in the
     * result).
     */
    ArrayList<Expression> expressions;
    private Expression[] expressionArray;
    private Expression having;
    private Expression condition;

    /**
     * The visible columns (the ones required in the result).
     */
    int visibleColumnCount;

    private int distinctColumnCount;
    private ArrayList<SelectOrderBy> orderList;
    private ArrayList<Expression> group;

    /**
     * The indexes of the group-by columns.
     */
    int[] groupIndex;

    /**
     * Whether a column in the expression list is part of a group-by.
     */
    boolean[] groupByExpression;

    /**
     * The current group-by values.
     */
    HashMap<Expression, Object> currentGroup;

    private int havingIndex;
    private boolean isGroupQuery, isGroupSortedQuery;
    private boolean isForUpdate, isForUpdateMvcc;
    private double cost;
    private boolean isQuickAggregateQuery, isDistinctQuery;
    private boolean isPrepared, checkInit;
    private boolean sortUsingIndex;
    private SortOrder sort;
    private Query rewrittenQuery;

    /**
     * The id of the current group.
     */
    int currentGroupRowId;

    public Select(Session session) {
        super(session);
    }

    @Override
    public boolean isUnion() {
        return false;
    }

    /**
     * Add a table to the query.
     *
     * @param filter the table to add
     * @param isTop if the table can be the first table in the query plan
     */
    public void addTableFilter(TableFilter filter, boolean isTop) {
        // Oracle doesn't check on duplicate aliases
        // String alias = filter.getAlias();
        // if (filterNames.contains(alias)) {
        //     throw Message.getSQLException(
        //         ErrorCode.DUPLICATE_TABLE_ALIAS, alias);
        // }
        // filterNames.add(alias);
        filters.add(filter);
        if (isTop) {
            topFilters.add(filter);
        }
    }

    public ArrayList<TableFilter> getTopFilters() {
        return topFilters;
    }

    public void setExpressions(ArrayList<Expression> expressions) {
        this.expressions = expressions;
    }

    /**
     * Called if this query contains aggregate functions.
     */
    public void setGroupQuery() {
        isGroupQuery = true;
    }

    public void setGroupBy(ArrayList<Expression> group) {
        this.group = group;
    }

    public ArrayList<Expression> getGroupBy() {
        return group;
    }

    public HashMap<Expression, Object> getCurrentGroup() {
        return currentGroup;
    }

    public int getCurrentGroupRowId() {
        return currentGroupRowId;
    }

    @Override
    public void setOrder(ArrayList<SelectOrderBy> order) {
        orderList = order;
    }

    @Override
    public boolean hasOrder() {
        return orderList != null || sort != null;
    }

    /**
     * Add a condition to the list of conditions.
     *
     * @param cond the condition to add
     */
    public void addCondition(Expression cond) {
        if (condition == null) {
            condition = cond;
        } else {
            condition = new ConditionAndOr(ConditionAndOr.AND, cond, condition);
        }
    }

    public Expression getCondition() {
        return condition;
    }

    private LazyResult queryGroupSorted(int columnCount, ResultTarget result) {
        LazyResultGroupSorted lazyResult = new LazyResultGroupSorted(expressionArray, columnCount);
        if (result == null) {
            return lazyResult;
        }
        while (lazyResult.next()) {
            result.addRow(lazyResult.currentRow());
        }
        return null;
    }

    /**
     * Create a row with the current values, for queries with group-sort.
     *
     * @param keyValues the key values
     * @param columnCount the number of columns
     * @return the row
     */
    Value[] createGroupSortedRow(Value[] keyValues, int columnCount) {
        Value[] row = new Value[columnCount];
        for (int j = 0; groupIndex != null && j < groupIndex.length; j++) {
            row[groupIndex[j]] = keyValues[j];
        }
        for (int j = 0; j < columnCount; j++) {
            if (groupByExpression != null && groupByExpression[j]) {
                continue;
            }
            Expression expr = expressions.get(j);
            row[j] = expr.getValue(session);
        }
        if (isHavingNullOrFalse(row)) {
            return null;
        }
        row = keepOnlyDistinct(row, columnCount);
        return row;
    }

    private Value[] keepOnlyDistinct(Value[] row, int columnCount) {
        if (columnCount == distinctColumnCount) {
            return row;
        }
        // remove columns so that 'distinct' can filter duplicate rows
        return Arrays.copyOf(row, distinctColumnCount);
    }

    private boolean isHavingNullOrFalse(Value[] row) {
        return havingIndex >= 0 && !row[havingIndex].getBoolean();
    }

    private Index getGroupSortedIndex() {
        if (groupIndex == null || groupByExpression == null) {
            return null;
        }
        ArrayList<Index> indexes = topTableFilter.getTable().getIndexes();
        if (indexes != null) {
            for (Index index : indexes) {
                if (index.getIndexType().isScan()) {
                    continue;
                }
                if (index.getIndexType().isHash()) {
                    // does not allow scanning entries
                    continue;
                }
                if (isGroupSortedIndex(topTableFilter, index)) {
                    return index;
                }
            }
        }
        return null;
    }

    private boolean isGroupSortedIndex(TableFilter tableFilter, Index index) {
        // check that all the GROUP BY expressions are part of the index
        Column[] indexColumns = index.getColumns();
        // also check that the first columns in the index are grouped
        boolean[] grouped = new boolean[indexColumns.length];
        outerLoop:
        for (int i = 0, size = expressions.size(); i < size; i++) {
            if (!groupByExpression[i]) {
                continue;
            }
            Expression expr = expressions.get(i).getNonAliasExpression();
            if (!(expr instanceof ExpressionColumn)) {
                return false;
            }
            ExpressionColumn exprCol = (ExpressionColumn) expr;
            for (int j = 0; j < indexColumns.length; ++j) {
                if (tableFilter == exprCol.getTableFilter()) {
                    if (indexColumns[j].equals(exprCol.getColumn())) {
                        grouped[j] = true;
                        continue outerLoop;
                    }
                }
            }
            // We didn't find a matching index column
            // for one group by expression
            return false;
        }
        // check that the first columns in the index are grouped
        // good: index(a, b, c); group by b, a
        // bad: index(a, b, c); group by a, c
        for (int i = 1; i < grouped.length; i++) {
            if (!grouped[i - 1] && grouped[i]) {
                return false;
            }
        }
        return true;
    }

    private int getGroupByExpressionCount() {
        if (groupByExpression == null) {
            return 0;
        }
        int count = 0;
        for (boolean b : groupByExpression) {
            if (b) {
                ++count;
            }
        }
        return count;
    }

    boolean isConditionMet() {
        return condition == null || condition.getBooleanValue(session);
    }

    private void queryGroup(int columnCount, LocalResult result) {
        ValueHashMap<HashMap<Expression, Object>> groups =
                ValueHashMap.newInstance();
        int rowNumber = 0;
        setCurrentRowNumber(0);
        currentGroup = null;
        ValueArray defaultGroup = ValueArray.get(new Value[0]);
        int sampleSize = getSampleSizeValue(session);
        while (topTableFilter.next()) {
            setCurrentRowNumber(rowNumber + 1);
            if (isConditionMet()) {
                Value key;
                rowNumber++;
                if (groupIndex == null) {
                    key = defaultGroup;
                } else {
                    Value[] keyValues = new Value[groupIndex.length];
                    // update group
                    for (int i = 0; i < groupIndex.length; i++) {
                        int idx = groupIndex[i];
                        Expression expr = expressions.get(idx);
                        keyValues[i] = expr.getValue(session);
                    }
                    key = ValueArray.get(keyValues);
                }
                HashMap<Expression, Object> values = groups.get(key);
                if (values == null) {
                    values = new HashMap<>();
                    groups.put(key, values);
                }
                currentGroup = values;
                currentGroupRowId++;
                for (int i = 0; i < columnCount; i++) {
                    if (groupByExpression == null || !groupByExpression[i]) {
                        Expression expr = expressions.get(i);
                        expr.updateAggregate(session);
                    }
                }
                if (sampleSize > 0 && rowNumber >= sampleSize) {
                    break;
                }
            }
        }
        if (groupIndex == null && groups.size() == 0) {
            groups.put(defaultGroup, new HashMap<Expression, Object>());
        }
        ArrayList<Value> keys = groups.keys();
        for (Value v : keys) {
            ValueArray key = (ValueArray) v;
            currentGroup = groups.get(key);
            Value[] keyValues = key.getList();
            Value[] row = new Value[columnCount];
            for (int j = 0; groupIndex != null && j < groupIndex.length; j++) {
                row[groupIndex[j]] = keyValues[j];
            }
            for (int j = 0; j < columnCount; j++) {
                if (groupByExpression != null && groupByExpression[j]) {
                    continue;
                }
                Expression expr = expressions.get(j);
                row[j] = expr.getValue(session);
            }
            if (isHavingNullOrFalse(row)) {
                continue;
            }
            row = keepOnlyDistinct(row, columnCount);
            result.addRow(row);
        }
    }

    /**
     * Get the index that matches the ORDER BY list, if one exists. This is to
     * avoid running a separate ORDER BY if an index can be used. This is
     * specially important for large result sets, if only the first few rows are
     * important (LIMIT is used)
     *
     * @return the index if one is found
     */
    private Index getSortIndex() {
        if (sort == null) {
            return null;
        }
        ArrayList<Column> sortColumns = New.arrayList();
        for (int idx : sort.getQueryColumnIndexes()) {
            if (idx < 0 || idx >= expressions.size()) {
                throw DbException.getInvalidValueException("ORDER BY", idx + 1);
            }
            Expression expr = expressions.get(idx);
            expr = expr.getNonAliasExpression();
            if (expr.isConstant()) {
                continue;
            }
            if (!(expr instanceof ExpressionColumn)) {
                return null;
            }
            ExpressionColumn exprCol = (ExpressionColumn) expr;
            if (exprCol.getTableFilter() != topTableFilter) {
                return null;
            }
            sortColumns.add(exprCol.getColumn());
        }
        Column[] sortCols = sortColumns.toArray(new Column[0]);
        if (sortCols.length == 0) {
            // sort just on constants - can use scan index
            return topTableFilter.getTable().getScanIndex(session);
        }
        ArrayList<Index> list = topTableFilter.getTable().getIndexes();
        if (list != null) {
            int[] sortTypes = sort.getSortTypesWithNullPosition();
            for (Index index : list) {
                if (index.getCreateSQL() == null) {
                    // can't use the scan index
                    continue;
                }
                if (index.getIndexType().isHash()) {
                    continue;
                }
                IndexColumn[] indexCols = index.getIndexColumns();
                if (indexCols.length < sortCols.length) {
                    continue;
                }
                boolean ok = true;
                for (int j = 0; j < sortCols.length; j++) {
                    // the index and the sort order must start
                    // with the exact same columns
                    IndexColumn idxCol = indexCols[j];
                    Column sortCol = sortCols[j];
                    if (idxCol.column != sortCol) {
                        ok = false;
                        break;
                    }
                    if (SortOrder.addExplicitNullPosition(idxCol.sortType) != sortTypes[j]) {
                        ok = false;
                        break;
                    }
                }
                if (ok) {
                    return index;
                }
            }
        }
        if (sortCols.length == 1 && sortCols[0].getColumnId() == -1) {
            // special case: order by _ROWID_
            Index index = topTableFilter.getTable().getScanIndex(session);
            if (index.isRowIdIndex()) {
                return index;
            }
        }
        return null;
    }

    private void queryDistinct(ResultTarget result, long limitRows) {
        // limitRows must be long, otherwise we get an int overflow
        // if limitRows is at or near Integer.MAX_VALUE
        // limitRows is never 0 here
        if (limitRows > 0 && offsetExpr != null) {
            int offset = offsetExpr.getValue(session).getInt();
            if (offset > 0) {
                limitRows += offset;
            }
        }
        int rowNumber = 0;
        setCurrentRowNumber(0);
        Index index = topTableFilter.getIndex();
        SearchRow first = null;
        int columnIndex = index.getColumns()[0].getColumnId();
        int sampleSize = getSampleSizeValue(session);
        while (true) {
            setCurrentRowNumber(rowNumber + 1);
            Cursor cursor = index.findNext(session, first, null);
            if (!cursor.next()) {
                break;
            }
            SearchRow found = cursor.getSearchRow();
            Value value = found.getValue(columnIndex);
            if (first == null) {
                first = topTableFilter.getTable().getTemplateSimpleRow(true);
            }
            first.setValue(columnIndex, value);
            Value[] row = { value };
            result.addRow(row);
            rowNumber++;
            if ((sort == null || sortUsingIndex) && limitRows > 0 &&
                    rowNumber >= limitRows) {
                break;
            }
            if (sampleSize > 0 && rowNumber >= sampleSize) {
                break;
            }
        }
    }

    private LazyResult queryFlat(int columnCount, ResultTarget result, long limitRows) {
        // limitRows must be long, otherwise we get an int overflow
        // if limitRows is at or near Integer.MAX_VALUE
        // limitRows is never 0 here
        if (limitRows > 0 && offsetExpr != null) {
            int offset = offsetExpr.getValue(session).getInt();
            if (offset > 0) {
                limitRows += offset;
            }
        }
        ArrayList<Row> forUpdateRows = null;
        if (isForUpdateMvcc) {
            forUpdateRows = New.arrayList();
        }
        int sampleSize = getSampleSizeValue(session);
        LazyResultQueryFlat lazyResult = new LazyResultQueryFlat(expressionArray,
                sampleSize, columnCount);
        if (result == null) {
            return lazyResult;
        }
        while (lazyResult.next()) {
            if (isForUpdateMvcc) {
                topTableFilter.lockRowAdd(forUpdateRows);
            }
            result.addRow(lazyResult.currentRow());
            if ((sort == null || sortUsingIndex) && limitRows > 0 &&
                    result.getRowCount() >= limitRows) {
                break;
            }
        }
        if (isForUpdateMvcc) {
            topTableFilter.lockRows(forUpdateRows);
        }
        return null;
    }

    private void queryQuick(int columnCount, ResultTarget result) {
        Value[] row = new Value[columnCount];
        for (int i = 0; i < columnCount; i++) {
            Expression expr = expressions.get(i);
            row[i] = expr.getValue(session);
        }
        result.addRow(row);
    }

    @Override
    public ResultInterface queryMeta() {
        if (rewrittenQuery != null) {
            return rewrittenQuery.queryMeta();
        }
        LocalResult result = new LocalResult(session, expressionArray,
                visibleColumnCount);
        result.done();
        return result;
    }

    @Override
    protected ResultInterface queryWithoutCache(int maxRows, ResultTarget target) {
        if (rewrittenQuery != null) {
            synchronizeRewrittenParameters();
            try {
                OR_TO_UNION_EXECUTION.set(Boolean.TRUE);
                return rewrittenQuery.queryWithoutCacheDirect(maxRows, target);
            } finally {
                OR_TO_UNION_EXECUTION.remove();
            }
        }
        int limitRows = maxRows == 0 ? -1 : maxRows;
        if (limitExpr != null) {
            Value v = limitExpr.getValue(session);
            int l = v == ValueNull.INSTANCE ? -1 : v.getInt();
            if (limitRows < 0) {
                limitRows = l;
            } else if (l >= 0) {
                limitRows = Math.min(l, limitRows);
            }
        }
        boolean lazy = session.isLazyQueryExecution() &&
                target == null && !isForUpdate && !isQuickAggregateQuery &&
                limitRows != 0 && offsetExpr == null && isReadOnly();
        int columnCount = expressions.size();
        LocalResult result = null;
        if (!lazy && (target == null ||
                !session.getDatabase().getSettings().optimizeInsertFromSelect)) {
            result = createLocalResult(result);
        }
        if (sort != null && (!sortUsingIndex || distinct)) {
            result = createLocalResult(result);
            result.setSortOrder(sort);
        }
        if (distinct && !isDistinctQuery) {
            result = createLocalResult(result);
            result.setDistinct();
        }
        if (randomAccessResult) {
            result = createLocalResult(result);
        }
        if (isGroupQuery && !isGroupSortedQuery) {
            result = createLocalResult(result);
        }
        if (!lazy && (limitRows >= 0 || offsetExpr != null)) {
            result = createLocalResult(result);
        }
        topTableFilter.startQuery(session);
        topTableFilter.reset();
        boolean exclusive = isForUpdate && !isForUpdateMvcc;
        if (isForUpdateMvcc) {
            if (isGroupQuery) {
                throw DbException.getUnsupportedException(
                        "MVCC=TRUE && FOR UPDATE && GROUP");
            } else if (distinct) {
                throw DbException.getUnsupportedException(
                        "MVCC=TRUE && FOR UPDATE && DISTINCT");
            } else if (isQuickAggregateQuery) {
                throw DbException.getUnsupportedException(
                        "MVCC=TRUE && FOR UPDATE && AGGREGATE");
            } else if (topTableFilter.getJoin() != null) {
                throw DbException.getUnsupportedException(
                        "MVCC=TRUE && FOR UPDATE && JOIN");
            }
        }
        topTableFilter.lock(session, exclusive, exclusive);
        ResultTarget to = result != null ? result : target;
        lazy &= to == null;
        LazyResult lazyResult = null;
        if (limitRows != 0) {
            try {
                if (isQuickAggregateQuery) {
                    queryQuick(columnCount, to);
                } else if (isGroupQuery) {
                    if (isGroupSortedQuery) {
                        lazyResult = queryGroupSorted(columnCount, to);
                    } else {
                        queryGroup(columnCount, result);
                    }
                } else if (isDistinctQuery) {
                    queryDistinct(to, limitRows);
                } else {
                    lazyResult = queryFlat(columnCount, to, limitRows);
                }
            } finally {
                if (!lazy) {
                    resetJoinBatchAfterQuery();
                }
            }
        }
        assert lazy == (lazyResult != null): lazy;
        if (lazyResult != null) {
            if (limitRows > 0) {
                lazyResult.setLimit(limitRows);
            }
            return lazyResult;
        }
        if (offsetExpr != null) {
            result.setOffset(offsetExpr.getValue(session).getInt());
        }
        if (limitRows >= 0) {
            result.setLimit(limitRows);
        }
        if (result != null) {
            result.done();
            if (target != null) {
                while (result.next()) {
                    target.addRow(result.currentRow());
                }
                result.close();
                return null;
            }
            return result;
        }
        return null;
    }

    /**
     * Reset the batch-join after the query result is closed.
     */
    void resetJoinBatchAfterQuery() {
        JoinBatch jb = getJoinBatch();
        if (jb != null) {
            jb.reset(false);
        }
    }

    private LocalResult createLocalResult(LocalResult old) {
        return old != null ? old : new LocalResult(session, expressionArray,
                visibleColumnCount);
    }

    private void expandColumnList() {
        Database db = session.getDatabase();

        // the expressions may change within the loop
        for (int i = 0; i < expressions.size(); i++) {
            Expression expr = expressions.get(i);
            if (!expr.isWildcard()) {
                continue;
            }
            String schemaName = expr.getSchemaName();
            String tableAlias = expr.getTableAlias();
            if (tableAlias == null) {
                expressions.remove(i);
                for (TableFilter filter : filters) {
                    i = expandColumnList(filter, i);
                }
                i--;
            } else {
                TableFilter filter = null;
                for (TableFilter f : filters) {
                    if (db.equalsIdentifiers(tableAlias, f.getTableAlias())) {
                        if (schemaName == null ||
                                db.equalsIdentifiers(schemaName,
                                        f.getSchemaName())) {
                            filter = f;
                            break;
                        }
                    }
                }
                if (filter == null) {
                    throw DbException.get(ErrorCode.TABLE_OR_VIEW_NOT_FOUND_1,
                            tableAlias);
                }
                expressions.remove(i);
                i = expandColumnList(filter, i);
                i--;
            }
        }
    }

    private int expandColumnList(TableFilter filter, int index) {
        Table t = filter.getTable();
        String alias = filter.getTableAlias();
        Column[] columns = t.getColumns();
        for (Column c : columns) {
            if (!c.getVisible()) {
                continue;
            }
            if (filter.isNaturalJoinColumn(c)) {
                continue;
            }
            String name = filter.getDerivedColumnName(c);
            ExpressionColumn ec = new ExpressionColumn(
                    session.getDatabase(), null, alias, name != null ? name : c.getName());
            expressions.add(index++, ec);
        }
        return index;
    }

    @Override
    public void init() {
        if (SysProperties.CHECK && checkInit) {
            DbException.throwInternalError();
        }
        expandColumnList();
        visibleColumnCount = expressions.size();
        ArrayList<String> expressionSQL;
        if (orderList != null || group != null) {
            expressionSQL = New.arrayList();
            for (int i = 0; i < visibleColumnCount; i++) {
                Expression expr = expressions.get(i);
                expr = expr.getNonAliasExpression();
                String sql = expr.getSQL();
                expressionSQL.add(sql);
            }
        } else {
            expressionSQL = null;
        }
        if (orderList != null) {
            initOrder(session, expressions, expressionSQL, orderList,
                    visibleColumnCount, distinct, filters);
        }
        distinctColumnCount = expressions.size();
        if (having != null) {
            expressions.add(having);
            havingIndex = expressions.size() - 1;
            having = null;
        } else {
            havingIndex = -1;
        }

        Database db = session.getDatabase();

        // first the select list (visible columns),
        // then 'ORDER BY' expressions,
        // then 'HAVING' expressions,
        // and 'GROUP BY' expressions at the end
        if (group != null) {
            int size = group.size();
            int expSize = expressionSQL.size();
            groupIndex = new int[size];
            for (int i = 0; i < size; i++) {
                Expression expr = group.get(i);
                String sql = expr.getSQL();
                int found = -1;
                for (int j = 0; j < expSize; j++) {
                    String s2 = expressionSQL.get(j);
                    if (db.equalsIdentifiers(s2, sql)) {
                        found = j;
                        break;
                    }
                }
                if (found < 0) {
                    // special case: GROUP BY a column alias
                    for (int j = 0; j < expSize; j++) {
                        Expression e = expressions.get(j);
                        if (db.equalsIdentifiers(sql, e.getAlias())) {
                            found = j;
                            break;
                        }
                        sql = expr.getAlias();
                        if (db.equalsIdentifiers(sql, e.getAlias())) {
                            found = j;
                            break;
                        }
                    }
                }
                if (found < 0) {
                    int index = expressions.size();
                    groupIndex[i] = index;
                    expressions.add(expr);
                } else {
                    groupIndex[i] = found;
                }
            }
            groupByExpression = new boolean[expressions.size()];
            for (int gi : groupIndex) {
                groupByExpression[gi] = true;
            }
            group = null;
        }
        // map columns in select list and condition
        for (TableFilter f : filters) {
            mapColumns(f, 0);
        }
        if (havingIndex >= 0) {
            Expression expr = expressions.get(havingIndex);
            SelectListColumnResolver res = new SelectListColumnResolver(this);
            expr.mapColumns(res, 0);
        }
        checkInit = true;
    }

    @Override
    public void prepare() {
        if (isPrepared) {
            // sometimes a subquery is prepared twice (CREATE TABLE AS SELECT)
            return;
        }
        if (SysProperties.CHECK && !checkInit) {
            DbException.throwInternalError("not initialized");
        }
        if (orderList != null) {
            sort = prepareOrder(orderList, expressions.size());
            orderList = null;
        }
        ColumnNamer columnNamer = new ColumnNamer(session);
        for (int i = 0; i < expressions.size(); i++) {
            Expression e = expressions.get(i);
            String proposedColumnName = e.getAlias();
            String columnName = columnNamer.getColumnName(e, i, proposedColumnName);
            // if the name changed, create an alias
            if (!columnName.equals(proposedColumnName)) {
                e = new Alias(e, columnName, true);
            }
            expressions.set(i, e.optimize(session));
        }
        if (condition != null) {
            condition = condition.optimize(session);
            for (TableFilter f : filters) {
                // outer joins: must not add index conditions such as
                // "c is null" - example:
                // create table parent(p int primary key) as select 1;
                // create table child(c int primary key, pc int);
                // insert into child values(2, 1);
                // select p, c from parent
                // left outer join child on p = pc where c is null;
                if (!f.isJoinOuter() && !f.isJoinOuterIndirect()) {
                    condition.createIndexConditions(session, f);
                }
            }
        }
        if (isGroupQuery && groupIndex == null &&
                havingIndex < 0 && filters.size() == 1) {
            if (condition == null) {
                Table t = filters.get(0).getTable();
                ExpressionVisitor optimizable = ExpressionVisitor.
                        getOptimizableVisitor(t);
                isQuickAggregateQuery = isEverything(optimizable);
            }
        }
        cost = preparePlan(session.isParsingCreateView());
        if (condition != null) {
            rewrittenQuery = tryRewriteOrToUnion();
            if (rewrittenQuery != null) {
                cost = rewrittenQuery.getCost();
                isPrepared = true;
                return;
            }
        }
        if (distinct && session.getDatabase().getSettings().optimizeDistinct &&
                !isGroupQuery && filters.size() == 1 &&
                expressions.size() == 1 && condition == null) {
            Expression expr = expressions.get(0);
            expr = expr.getNonAliasExpression();
            if (expr instanceof ExpressionColumn) {
                Column column = ((ExpressionColumn) expr).getColumn();
                int selectivity = column.getSelectivity();
                Index columnIndex = topTableFilter.getTable().
                        getIndexForColumn(column, false, true);
                if (columnIndex != null &&
                        selectivity != Constants.SELECTIVITY_DEFAULT &&
                        selectivity < 20) {
                    // the first column must be ascending
                    boolean ascending = columnIndex.
                            getIndexColumns()[0].sortType == SortOrder.ASCENDING;
                    Index current = topTableFilter.getIndex();
                    // if another index is faster
                    if (columnIndex.canFindNext() && ascending &&
                            (current == null ||
                            current.getIndexType().isScan() ||
                            columnIndex == current)) {
                        IndexType type = columnIndex.getIndexType();
                        // hash indexes don't work, and unique single column
                        // indexes don't work
                        if (!type.isHash() && (!type.isUnique() ||
                                columnIndex.getColumns().length > 1)) {
                            topTableFilter.setIndex(columnIndex);
                            isDistinctQuery = true;
                        }
                    }
                }
            }
        }
        if (sort != null && !isQuickAggregateQuery && !isGroupQuery) {
            Index index = getSortIndex();
            Index current = topTableFilter.getIndex();
            if (index != null && current != null) {
                if (current.getIndexType().isScan() || current == index) {
                    topTableFilter.setIndex(index);
                    if (!topTableFilter.hasInComparisons()) {
                        // in(select ...) and in(1,2,3) may return the key in
                        // another order
                        sortUsingIndex = true;
                    }
                } else if (index.getIndexColumns() != null
                        && index.getIndexColumns().length >= current
                                .getIndexColumns().length) {
                    IndexColumn[] sortColumns = index.getIndexColumns();
                    IndexColumn[] currentColumns = current.getIndexColumns();
                    boolean swapIndex = false;
                    for (int i = 0; i < currentColumns.length; i++) {
                        if (sortColumns[i].column != currentColumns[i].column) {
                            swapIndex = false;
                            break;
                        }
                        if (sortColumns[i].sortType != currentColumns[i].sortType) {
                            swapIndex = true;
                        }
                    }
                    if (swapIndex) {
                        topTableFilter.setIndex(index);
                        sortUsingIndex = true;
                    }
                }
            }
        }
        if (!isQuickAggregateQuery && isGroupQuery &&
                getGroupByExpressionCount() > 0) {
            Index index = getGroupSortedIndex();
            Index current = topTableFilter.getIndex();
            if (index != null && current != null && (current.getIndexType().isScan() ||
                    current == index)) {
                topTableFilter.setIndex(index);
                isGroupSortedQuery = true;
            }
        }
        expressionArray = expressions.toArray(new Expression[0]);
        isPrepared = true;
    }

    @Override
    public void prepareJoinBatch() {
        if (rewrittenQuery != null) {
            return;
        }
        ArrayList<TableFilter> list = New.arrayList();
        TableFilter f = getTopTableFilter();
        do {
            if (f.getNestedJoin() != null) {
                // we do not support batching with nested joins
                return;
            }
            list.add(f);
            f = f.getJoin();
        } while (f != null);
        TableFilter[] fs = list.toArray(new TableFilter[0]);
        // prepare join batch
        JoinBatch jb = null;
        for (int i = fs.length - 1; i >= 0; i--) {
            jb = fs[i].prepareJoinBatch(jb, fs, i);
        }
    }

    public JoinBatch getJoinBatch() {
        return rewrittenQuery == null && topTableFilter != null ? topTableFilter.getJoinBatch() : null;
    }

    @Override
    public double getCost() {
        if (rewrittenQuery != null) {
            return rewrittenQuery.getCost();
        }
        return cost;
    }

    @Override
    public HashSet<Table> getTables() {
        HashSet<Table> set = new HashSet<>();
        for (TableFilter filter : filters) {
            set.add(filter.getTable());
        }
        return set;
    }

    @Override
    public void fireBeforeSelectTriggers() {
        for (TableFilter filter : filters) {
            filter.getTable().fire(session, Trigger.SELECT, true);
        }
    }

    private double preparePlan(boolean parse) {
        TableFilter[] topArray = topFilters.toArray(new TableFilter[0]);
        for (TableFilter t : topArray) {
            t.setFullCondition(condition);
        }

        Optimizer optimizer = new Optimizer(topArray, condition, session);
        optimizer.optimize(parse);
        topTableFilter = optimizer.getTopFilter();
        double planCost = optimizer.getCost();

        setEvaluatableRecursive(topTableFilter);

        if (!parse) {
            topTableFilter.prepare();
        }
        return planCost;
    }

    private static final class CarrierProjection {

        private final String expressionSql;
        private final String alias;

        private CarrierProjection(String expressionSql, String alias) {
            this.expressionSql = expressionSql;
            this.alias = alias;
        }

    }

    private static final class AggregateRewritePlan {

        private final ArrayList<CarrierProjection> projections = New.arrayList();
        private final HashMap<String, String> projectionAliasesBySql = new HashMap<>();
        private final HashMap<String, String> aggregateReplacements = new HashMap<>();
        private final HashMap<String, String> groupReplacements = new HashMap<>();
        private final ArrayList<String> groupByAliases = New.arrayList();
        private boolean hasAggregates;

    }

    private static final class BooleanRewriteAnalysis {

        private final String originalConditionSql;
        private final ArrayList<String> expandedBranchConditions;

        private BooleanRewriteAnalysis(String originalConditionSql, ArrayList<String> expandedBranchConditions) {
            this.originalConditionSql = originalConditionSql;
            this.expandedBranchConditions = expandedBranchConditions;
        }

    }

    private static final class BranchExpansionState {

        private int orGroupCount;

    }

    private enum RewriteMode {

        FLAT,
        CARRIER

    }

    private static final class QueryProbe {

        private final Query query;
        private final double cost;
        private final boolean indexed;

        private QueryProbe(Query query, double cost, boolean indexed) {
            this.query = query;
            this.cost = cost;
            this.indexed = indexed;
        }

    }

    private static final class BranchPlan {

        private final String branchConditionSql;
        private final double cost;
        private final boolean indexed;

        private BranchPlan(String branchConditionSql, double cost, boolean indexed) {
            this.branchConditionSql = branchConditionSql;
            this.cost = cost;
            this.indexed = indexed;
        }

    }

    private static final class RewriteDebugStats {

        private final int preparedProbeCount;
        private final int duplicatePrepareCount;
        private final int probeCacheHits;
        private final boolean carrierMode;
        private final boolean rawIndexedBranch;
        private final boolean partitionedIndexedBranch;
        private final boolean rewriteAccepted;
        private final double originalCost;
        private final double rewrittenCost;
        private final String[] orderedBranchConditions;

        private RewriteDebugStats(int preparedProbeCount, int duplicatePrepareCount, int probeCacheHits,
                boolean carrierMode, boolean rawIndexedBranch, boolean partitionedIndexedBranch,
                boolean rewriteAccepted, double originalCost, double rewrittenCost,
                ArrayList<String> orderedBranchConditions) {
            this.preparedProbeCount = preparedProbeCount;
            this.duplicatePrepareCount = duplicatePrepareCount;
            this.probeCacheHits = probeCacheHits;
            this.carrierMode = carrierMode;
            this.rawIndexedBranch = rawIndexedBranch;
            this.partitionedIndexedBranch = partitionedIndexedBranch;
            this.rewriteAccepted = rewriteAccepted;
            this.originalCost = originalCost;
            this.rewrittenCost = rewrittenCost;
            this.orderedBranchConditions = orderedBranchConditions == null
                    ? null
                    : orderedBranchConditions.toArray(new String[0]);
        }

    }

    private final class RewriteDecisionContext {

        private final HashMap<String, QueryProbe> probeCache = new HashMap<>();
        private final HashSet<String> preparedSql = new HashSet<>();
        private int preparedProbeCount;
        private int duplicatePrepareCount;
        private int probeCacheHits;
        private RewriteMode rewriteMode;
        private boolean rawIndexedBranch;
        private boolean partitionedIndexedBranch;
        private boolean rewriteAccepted;
        private double originalCost = Double.NaN;
        private double rewrittenCost = Double.NaN;
        private ArrayList<String> orderedBranchConditions;

        // Branch ordering, index checks, and final cost gating all probe the same SQL shapes.
        // Reusing prepared queries here avoids paying multiple prepare() passes per rewrite attempt.
        private QueryProbe probeQuery(String sql) {
            QueryProbe probe = probeCache.get(sql);
            if (probe != null) {
                probeCacheHits++;
                return probe;
            }
            if (!preparedSql.add(sql)) {
                duplicatePrepareCount++;
            }
            Query query = prepareQuery(sql);
            if (query == null) {
                return null;
            }
            probe = new QueryProbe(query, query.getCost(), isIndexDrivenBranch(query));
            probeCache.put(sql, probe);
            preparedProbeCount++;
            return probe;
        }

        private RewriteDebugStats snapshot() {
            return new RewriteDebugStats(preparedProbeCount, duplicatePrepareCount, probeCacheHits,
                    rewriteMode == RewriteMode.CARRIER, rawIndexedBranch, partitionedIndexedBranch,
                    rewriteAccepted, originalCost, rewrittenCost, orderedBranchConditions);
        }

    }

    private Query tryRewriteOrToUnion() {
        RewriteDecisionContext decisionContext = new RewriteDecisionContext();
        if (Boolean.TRUE.equals(OR_TO_UNION_REWRITE_DISABLED.get())
                || !session.getDatabase().getSettings().optimizeOrToUnion
                || condition == null
                || sampleSizeExpr != null
                || isForUpdate
                || filters.isEmpty()
                || topFilters.isEmpty()) {
            OR_TO_UNION_LAST_DEBUG_STATS.set(decisionContext.snapshot());
            return null;
        }
        try {
            if (usesRowIdExpression() || hasViewOrRecursiveFilter() || filters.size() > OR_TO_UNION_MAX_JOIN_FILTERS) {
                return null;
            }
            BooleanRewriteAnalysis rewriteAnalysis = analyzeBooleanRewriteCondition();
            if (rewriteAnalysis == null) {
                return null;
            }
            RewriteMode rewriteMode = chooseRewriteMode();
            decisionContext.rewriteMode = rewriteMode;
            if (!shouldAttemptExpensiveRewrite(rewriteAnalysis, rewriteMode)) {
                return null;
            }
            String fromSql = buildQueryFromSQL();
            if (fromSql == null) {
                return null;
            }
            ArrayList<BranchPlan> branchPlans = orderBranchConditions(decisionContext, fromSql,
                    rewriteAnalysis.expandedBranchConditions);
            if (branchPlans == null) {
                return null;
            }
            decisionContext.rawIndexedBranch = hasIndexedBranch(branchPlans);
            if (!decisionContext.rawIndexedBranch) {
                return null;
            }
            ArrayList<String> orderedBranchConditions = extractOrderedBranchConditions(branchPlans);
            decisionContext.orderedBranchConditions = orderedBranchConditions;
            ArrayList<String> partitionedBranchConditions = buildPartitionedBranchConditions(orderedBranchConditions);
            if (partitionedBranchConditions == null) {
                return null;
            }
            decisionContext.partitionedIndexedBranch = hasIndexedBranchAccess(decisionContext, fromSql,
                    partitionedBranchConditions);
            if (!decisionContext.partitionedIndexedBranch) {
                return null;
            }
            QueryProbe originalQuery = decisionContext.probeQuery(
                    buildExecutableSelectSQL(fromSql, rewriteAnalysis.originalConditionSql));
            if (originalQuery == null) {
                return null;
            }
            decisionContext.originalCost = originalQuery.cost;
            Query query = rewriteMode == RewriteMode.CARRIER
                    ? buildAggregateCarrierRewrite(decisionContext, fromSql, partitionedBranchConditions)
                    : buildFlatCarrierRewrite(decisionContext, fromSql, partitionedBranchConditions);
            if (query == null || !costImprovementPassesThreshold(decisionContext.originalCost,
                    decisionContext.rewrittenCost, rewriteMode, rewriteAnalysis.expandedBranchConditions.size())) {
                return null;
            }
            decisionContext.rewriteAccepted = true;
            return query;
        } finally {
            OR_TO_UNION_LAST_DEBUG_STATS.set(decisionContext.snapshot());
        }
    }

    private BooleanRewriteAnalysis analyzeBooleanRewriteCondition() {
        if (!condition.isEverything(ExpressionVisitor.READONLY_VISITOR)
                || !condition.isEverything(ExpressionVisitor.QUERY_COMPARABLE_VISITOR)) {
            return null;
        }
        // Expand a limited AND/OR subtree into DNF so queries like
        // (A OR B) AND (C OR D) can reuse the same UNION ALL carrier path without
        // relying on database-specific row identity columns.
        BranchExpansionState expansionState = new BranchExpansionState();
        ArrayList<ArrayList<Expression>> expandedBranches = expandConditionBranches(condition, expansionState, false);
        if (expandedBranches == null || expansionState.orGroupCount <= 0 || expandedBranches.size() < 2) {
            return null;
        }
        ArrayList<String> expandedBranchConditions = buildExpandedBranchConditions(expandedBranches);
        if (expandedBranchConditions == null || expandedBranchConditions.size() < 2) {
            return null;
        }
        return new BooleanRewriteAnalysis(StringUtils.unEnclose(condition.getSQL()), expandedBranchConditions);
    }

    private Query prepareQuery(String sql) {
        Prepared prepared;
        try {
            OR_TO_UNION_REWRITE_DISABLED.set(Boolean.TRUE);
            prepared = session.prepare(sql);
        } catch (DbException ex) {
            return null;
        } finally {
            OR_TO_UNION_REWRITE_DISABLED.remove();
        }
        if (!(prepared instanceof Query)) {
            return null;
        }
        Query query = (Query) prepared;
        try {
            OR_TO_UNION_REWRITE_DISABLED.set(Boolean.TRUE);
            query.prepare();
        } catch (DbException ex) {
            return null;
        } finally {
            OR_TO_UNION_REWRITE_DISABLED.remove();
        }
        return query;
    }

    private Query buildFlatCarrierRewrite(RewriteDecisionContext decisionContext, String fromSql,
            ArrayList<String> partitionedBranchConditions) {
        String projectionSql = buildFlatCarrierProjectionSQL();
        if (projectionSql == null) {
            return null;
        }
        String unionAllSubquerySql = buildUnionAllSubquerySQL(fromSql, projectionSql, partitionedBranchConditions);
        return unionAllSubquerySql == null ? null
                : buildRewrittenQuery(decisionContext, buildFlatCarrierOuterSQL(unionAllSubquerySql));
    }

    private Query buildAggregateCarrierRewrite(RewriteDecisionContext decisionContext, String fromSql,
            ArrayList<String> partitionedBranchConditions) {
        AggregateRewritePlan plan = analyzeAggregateRewritePlan();
        if (plan == null) {
            return null;
        }
        String projectionSql = buildProjectionSQL(plan.projections);
        if (projectionSql == null) {
            return null;
        }
        String unionAllSubquerySql = buildUnionAllSubquerySQL(fromSql, projectionSql, partitionedBranchConditions);
        return unionAllSubquerySql == null ? null
                : buildRewrittenQuery(decisionContext, buildAggregateCarrierOuterSQL(unionAllSubquerySql, plan));
    }

    private String buildExecutableSelectSQL(String fromSql, String whereSql) {
        StatementBuilder builder = new StatementBuilder();
        builder.append("SELECT");
        if (distinct) {
            builder.append(" DISTINCT");
        }
        for (int i = 0; i < visibleColumnCount; i++) {
            builder.appendExceptFirst(",");
            builder.append('\n');
            builder.append(StringUtils.indent(expressions.get(i).getSQL(), 4, false));
        }
        builder.append("\nFROM ").append(fromSql);
        if (whereSql != null) {
            builder.append("\nWHERE ").append(whereSql);
        }
        appendGroupBySQL(builder);
        appendHavingSQL(builder);
        appendOrderSQL(builder);
        appendLimitOffsetSQL(builder);
        if (isForUpdate) {
            builder.append("\nFOR UPDATE");
        }
        return builder.toString();
    }

    private String buildFlatCarrierOuterSQL(String unionAllSubquerySql) {
        StatementBuilder builder = new StatementBuilder();
        builder.append("SELECT");
        if (distinct) {
            builder.append(" DISTINCT");
        }
        String outerAlias = Parser.quoteIdentifier(OR_TO_UNION_OUTER_ALIAS);
        for (int i = 0; i < visibleColumnCount; i++) {
            builder.appendExceptFirst(",");
            builder.append('\n');
            builder.append("    ").append(outerAlias).append('.').append(quoteCarrierAlias(i))
                    .append(" AS ").append(Parser.quoteIdentifier(expressions.get(i).getAlias()));
        }
        builder.append("\nFROM ").append(buildDerivedTableFromSQL(unionAllSubquerySql));
        appendCarrierOrderSQL(builder, false, null);
        appendLimitOffsetSQL(builder);
        return builder.toString();
    }

    private String buildAggregateCarrierOuterSQL(String unionAllSubquerySql, AggregateRewritePlan plan) {
        StatementBuilder builder = new StatementBuilder();
        builder.append("SELECT");
        if (distinct) {
            builder.append(" DISTINCT");
        }
        for (int i = 0; i < visibleColumnCount; i++) {
            builder.appendExceptFirst(",");
            builder.append('\n');
            builder.append("    ")
                    .append(rewriteAggregateCarrierSQL(
                            StringUtils.unEnclose(expressions.get(i).getNonAliasExpression().getSQL()), plan))
                    .append(" AS ").append(Parser.quoteIdentifier(expressions.get(i).getAlias()));
        }
        builder.append("\nFROM ").append(buildDerivedTableFromSQL(unionAllSubquerySql));
        appendAggregateGroupBySQL(builder, plan);
        appendAggregateHavingSQL(builder, plan);
        appendCarrierOrderSQL(builder, true, plan);
        appendLimitOffsetSQL(builder);
        return builder.toString();
    }

    private void appendAggregateGroupBySQL(StatementBuilder builder, AggregateRewritePlan plan) {
        if (plan.groupByAliases.isEmpty()) {
            return;
        }
        builder.append("\nGROUP BY ");
        builder.resetCount();
        for (String alias : plan.groupByAliases) {
            builder.appendExceptFirst(", ");
            builder.append(Parser.quoteIdentifier(alias));
        }
    }

    private void appendAggregateHavingSQL(StatementBuilder builder, AggregateRewritePlan plan) {
        if (havingIndex < 0) {
            return;
        }
        builder.append("\nHAVING ").append(rewriteAggregateCarrierSQL(
                StringUtils.unEnclose(expressions.get(havingIndex).getSQL()), plan));
    }

    private void appendGroupBySQL(StatementBuilder builder) {
        if (groupIndex != null) {
            builder.append("\nGROUP BY ");
            builder.resetCount();
            for (int gi : groupIndex) {
                Expression g = expressions.get(gi).getNonAliasExpression();
                builder.appendExceptFirst(", ");
                builder.append(StringUtils.unEnclose(g.getSQL()));
            }
        }
        if (group != null) {
            builder.append("\nGROUP BY ");
            builder.resetCount();
            for (Expression g : group) {
                builder.appendExceptFirst(", ");
                builder.append(StringUtils.unEnclose(g.getSQL()));
            }
        }
    }

    private void appendHavingSQL(StatementBuilder builder) {
        if (having != null) {
            builder.append("\nHAVING ").append(StringUtils.unEnclose(having.getSQL()));
        } else if (havingIndex >= 0) {
            builder.append("\nHAVING ").append(StringUtils.unEnclose(expressions.get(havingIndex).getSQL()));
        }
    }

    private void appendOrderSQL(StatementBuilder builder) {
        Expression[] exprList = expressions.toArray(new Expression[0]);
        if (sort != null) {
            builder.append("\nORDER BY ").append(sort.getSQL(exprList, visibleColumnCount));
        } else if (orderList != null) {
            builder.append("\nORDER BY ");
            builder.resetCount();
            for (SelectOrderBy o : orderList) {
                builder.appendExceptFirst(", ");
                builder.append(StringUtils.unEnclose(o.getSQL()));
            }
        }
    }

    private void appendLimitOffsetSQL(StatementBuilder builder) {
        if (limitExpr != null) {
            builder.append("\nLIMIT ").append(StringUtils.unEnclose(limitExpr.getSQL()));
            if (offsetExpr != null) {
                builder.append(" OFFSET ").append(StringUtils.unEnclose(offsetExpr.getSQL()));
            }
        }
        if (sampleSizeExpr != null) {
            builder.append("\nSAMPLE_SIZE ").append(StringUtils.unEnclose(sampleSizeExpr.getSQL()));
        }
    }

    private void appendCarrierOrderSQL(StatementBuilder builder, boolean aggregate,
            AggregateRewritePlan aggregatePlan) {
        if (sort == null) {
            if (orderList != null && !orderList.isEmpty()) {
                builder.append("\nORDER BY ");
                builder.resetCount();
                for (SelectOrderBy order : orderList) {
                    builder.appendExceptFirst(", ");
                    builder.append(StringUtils.unEnclose(order.getSQL()));
                }
            }
            return;
        }
        builder.append("\nORDER BY ");
        int[] indexes = sort.getQueryColumnIndexes();
        int[] sortTypes = sort.getSortTypes();
        String outerAlias = Parser.quoteIdentifier(OR_TO_UNION_OUTER_ALIAS);
        for (int i = 0; i < indexes.length; i++) {
            if (i > 0) {
                builder.append(", ");
            }
            int idx = indexes[i];
            if (idx < visibleColumnCount) {
                builder.append(idx + 1);
            } else if (aggregate) {
                builder.append(rewriteAggregateCarrierSQL(
                        StringUtils.unEnclose(expressions.get(idx).getNonAliasExpression().getSQL()), aggregatePlan));
            } else {
                builder.append(outerAlias).append('.').append(quoteCarrierAlias(idx));
            }
            appendSortType(builder, sortTypes[i]);
        }
    }

    private void appendSortType(StatementBuilder builder, int sortType) {
        if ((sortType & SortOrder.DESCENDING) != 0) {
            builder.append(" DESC");
        }
        if ((sortType & SortOrder.NULLS_FIRST) != 0) {
            builder.append(" NULLS FIRST");
        } else if ((sortType & SortOrder.NULLS_LAST) != 0) {
            builder.append(" NULLS LAST");
        }
    }

    private ArrayList<ArrayList<Expression>> expandConditionBranches(Expression expression,
            BranchExpansionState expansionState, boolean inOrGroup) {
        if (expression instanceof ConditionAndOr) {
            ConditionAndOr andOr = (ConditionAndOr) expression;
            if (andOr.getAndOrType() == ConditionAndOr.OR) {
                if (!inOrGroup && ++expansionState.orGroupCount > OR_TO_UNION_MAX_OR_GROUPS) {
                    return null;
                }
                ArrayList<ArrayList<Expression>> left = expandConditionBranches(andOr.getExpression(true),
                        expansionState, true);
                if (left == null) {
                    return null;
                }
                ArrayList<ArrayList<Expression>> right = expandConditionBranches(andOr.getExpression(false),
                        expansionState, true);
                return right == null ? null : mergeOrBranchSets(left, right);
            } else if (andOr.getAndOrType() == ConditionAndOr.AND) {
                ArrayList<ArrayList<Expression>> left = expandConditionBranches(andOr.getExpression(true),
                        expansionState, false);
                if (left == null) {
                    return null;
                }
                ArrayList<ArrayList<Expression>> right = expandConditionBranches(andOr.getExpression(false),
                        expansionState, false);
                return right == null ? null : combineAndBranchSets(left, right);
            }
        }
        ArrayList<ArrayList<Expression>> branches = New.arrayList();
        ArrayList<Expression> branch = New.arrayList();
        branch.add(expression);
        branches.add(branch);
        return branches;
    }

    private ArrayList<ArrayList<Expression>> mergeOrBranchSets(ArrayList<ArrayList<Expression>> left,
            ArrayList<ArrayList<Expression>> right) {
        LinkedHashMap<String, ArrayList<Expression>> merged = new LinkedHashMap<>();
        addBranches(merged, left);
        addBranches(merged, right);
        return merged.size() > OR_TO_UNION_MAX_EXPANDED_BRANCHES ? null : new ArrayList<>(merged.values());
    }

    private ArrayList<ArrayList<Expression>> combineAndBranchSets(ArrayList<ArrayList<Expression>> left,
            ArrayList<ArrayList<Expression>> right) {
        if ((long) left.size() * (long) right.size() > OR_TO_UNION_MAX_EXPANDED_BRANCHES) {
            return null;
        }
        LinkedHashMap<String, ArrayList<Expression>> combined = new LinkedHashMap<>();
        for (ArrayList<Expression> leftBranch : left) {
            for (ArrayList<Expression> rightBranch : right) {
                ArrayList<Expression> branch = new ArrayList<>(leftBranch.size() + rightBranch.size());
                branch.addAll(leftBranch);
                branch.addAll(rightBranch);
                combined.put(buildBranchKey(branch), branch);
                if (combined.size() > OR_TO_UNION_MAX_EXPANDED_BRANCHES) {
                    return null;
                }
            }
        }
        return new ArrayList<>(combined.values());
    }

    private void addBranches(LinkedHashMap<String, ArrayList<Expression>> branchMap,
            ArrayList<ArrayList<Expression>> branches) {
        for (ArrayList<Expression> branch : branches) {
            branchMap.put(buildBranchKey(branch), branch);
        }
    }

    private ArrayList<String> buildExpandedBranchConditions(ArrayList<ArrayList<Expression>> branches) {
        ArrayList<String> branchConditions = New.arrayList();
        HashSet<String> seen = new HashSet<>();
        for (ArrayList<Expression> branch : branches) {
            String branchConditionSql = buildBranchConditionSql(branch);
            if (branchConditionSql == null || !seen.add(branchConditionSql)) {
                continue;
            }
            branchConditions.add(branchConditionSql);
        }
        return branchConditions.size() > OR_TO_UNION_MAX_EXPANDED_BRANCHES ? null : branchConditions;
    }

    private String buildBranchConditionSql(ArrayList<Expression> conjuncts) {
        if (conjuncts.isEmpty()) {
            return null;
        }
        StatementBuilder builder = new StatementBuilder();
        HashSet<String> seen = new HashSet<>();
        for (Expression conjunct : conjuncts) {
            String conjunctSql = StringUtils.unEnclose(conjunct.getSQL());
            if (!seen.add(conjunctSql)) {
                continue;
            }
            builder.appendExceptFirst("\n    AND ");
            builder.append('(').append(conjunctSql).append(')');
        }
        return builder.length() == 0 ? null : builder.toString();
    }

    private String buildBranchKey(ArrayList<Expression> branch) {
        ArrayList<String> conjunctSqls = New.arrayList();
        HashSet<String> seen = new HashSet<>();
        for (Expression conjunct : branch) {
            String conjunctSql = StringUtils.unEnclose(conjunct.getSQL());
            if (seen.add(conjunctSql)) {
                conjunctSqls.add(conjunctSql);
            }
        }
        Collections.sort(conjunctSqls);
        StatementBuilder builder = new StatementBuilder();
        for (String conjunctSql : conjunctSqls) {
            builder.appendExceptFirst("\n&&\n");
            builder.append(conjunctSql);
        }
        return builder.toString();
    }

    private ArrayList<BranchPlan> orderBranchConditions(RewriteDecisionContext decisionContext, String fromSql,
            ArrayList<String> branchConditions) {
        ArrayList<BranchPlan> branchPlans = New.arrayList();
        for (String branchCondition : branchConditions) {
            QueryProbe branchQuery = decisionContext.probeQuery(buildBranchProbeSQL(fromSql, branchCondition));
            if (branchQuery == null) {
                return null;
            }
            branchPlans.add(new BranchPlan(branchCondition, branchQuery.cost, branchQuery.indexed));
        }
        Collections.sort(branchPlans, new Comparator<BranchPlan>() {
            @Override
            public int compare(BranchPlan left, BranchPlan right) {
                if (left.indexed != right.indexed) {
                    return left.indexed ? -1 : 1;
                }
                int costComparison = left.cost < right.cost ? -1 : left.cost > right.cost ? 1 : 0;
                if (costComparison != 0) {
                    return costComparison;
                }
                int lengthComparison = left.branchConditionSql.length() - right.branchConditionSql.length();
                return lengthComparison != 0 ? lengthComparison
                        : left.branchConditionSql.compareTo(right.branchConditionSql);
            }
        });
        return branchPlans;
    }

    private ArrayList<String> buildPartitionedBranchConditions(ArrayList<String> branchConditions) {
        ArrayList<String> partitionedBranchConditions = New.arrayList();
        String previousOrSql = null;
        for (String branchCondition : branchConditions) {
            String partitionedBranchCondition = buildPartitionedBranchCondition(branchCondition, previousOrSql);
            partitionedBranchConditions.add(partitionedBranchCondition);
            previousOrSql = previousOrSql == null ? branchCondition
                    : '(' + previousOrSql + ")\n    OR (" + branchCondition + ')';
        }
        return partitionedBranchConditions;
    }

    private String buildPartitionedBranchCondition(String branchSql, String previousOrSql) {
        if (previousOrSql == null) {
            return branchSql;
        }
        return '(' + branchSql + ")\n    AND NOT COALESCE((" + previousOrSql + "), FALSE)";
    }

    private boolean hasIndexedBranchAccess(RewriteDecisionContext decisionContext, String fromSql,
            ArrayList<String> partitionedBranchConditions) {
        boolean indexed = false;
        for (String partitionedBranchCondition : partitionedBranchConditions) {
            QueryProbe branchQuery = decisionContext.probeQuery(buildBranchProbeSQL(fromSql, partitionedBranchCondition));
            if (branchQuery == null) {
                return false;
            }
            indexed |= branchQuery.indexed;
        }
        return indexed;
    }

    private Query buildRewrittenQuery(RewriteDecisionContext decisionContext, String sql) {
        QueryProbe queryProbe = decisionContext.probeQuery(sql);
        if (queryProbe == null) {
            return null;
        }
        decisionContext.rewrittenCost = queryProbe.cost;
        return queryProbe.query;
    }

    private RewriteMode chooseRewriteMode() {
        return isGroupQuery ? RewriteMode.CARRIER : RewriteMode.FLAT;
    }

    private boolean shouldAttemptExpensiveRewrite(BooleanRewriteAnalysis rewriteAnalysis, RewriteMode rewriteMode) {
        int branchCount = rewriteAnalysis.expandedBranchConditions.size();
        boolean limited = limitExpr != null;
        boolean complexOrdering = distinct || hasOrder();
        boolean complexGrouping = isGroupQuery || group != null || groupIndex != null || having != null
                || havingIndex >= 0;
        boolean complexJoin = filters.size() > 1;
        // Large branch sets without LIMIT are where carrier rewrites are most likely to over-materialize.
        if (!limited && branchCount >= OR_TO_UNION_MAX_COMPLEX_BRANCHES_WITHOUT_LIMIT
                && (complexOrdering || complexGrouping || complexJoin)) {
            return false;
        }
        return rewriteMode != RewriteMode.CARRIER || limited
                || branchCount <= OR_TO_UNION_MAX_CARRIER_BRANCHES_WITHOUT_LIMIT
                || !(complexOrdering || complexGrouping || complexJoin);
    }

    private boolean hasIndexedBranch(ArrayList<BranchPlan> branchPlans) {
        for (BranchPlan branchPlan : branchPlans) {
            if (branchPlan.indexed) {
                return true;
            }
        }
        return false;
    }

    private ArrayList<String> extractOrderedBranchConditions(ArrayList<BranchPlan> branchPlans) {
        ArrayList<String> orderedConditions = New.arrayList();
        for (BranchPlan branchPlan : branchPlans) {
            orderedConditions.add(branchPlan.branchConditionSql);
        }
        return orderedConditions;
    }

    private boolean costImprovementPassesThreshold(double originalCost, double rewrittenCost, RewriteMode rewriteMode,
            int branchCount) {
        if (!(rewrittenCost < originalCost)) {
            return false;
        }
        double minImprovement = rewriteMode == RewriteMode.CARRIER
                ? OR_TO_UNION_MIN_CARRIER_COST_IMPROVEMENT
                : OR_TO_UNION_MIN_FLAT_COST_IMPROVEMENT;
        double minImprovementRatio = rewriteMode == RewriteMode.CARRIER
                ? OR_TO_UNION_MIN_CARRIER_COST_IMPROVEMENT_RATIO
                : OR_TO_UNION_MIN_FLAT_COST_IMPROVEMENT_RATIO;
        if (isPotentiallyLargeRewrite(branchCount)) {
            minImprovement *= 2d;
            minImprovementRatio *= 2d;
        }
        return originalCost - rewrittenCost >= Math.max(minImprovement, originalCost * minImprovementRatio);
    }

    private boolean isPotentiallyLargeRewrite(int branchCount) {
        return limitExpr == null && branchCount > 2
                && (distinct || hasOrder() || filters.size() > 1 || isGroupQuery || group != null
                        || groupIndex != null || having != null || havingIndex >= 0);
    }

    private String buildBranchProbeSQL(String fromSql, String whereSql) {
        return "SELECT\n    1\nFROM " + fromSql + "\nWHERE " + whereSql;
    }

    private String buildBranchSelectSQL(String fromSql, String projectionSql, String whereSql) {
        StringBuilder builder = new StringBuilder("SELECT ");
        builder.append(projectionSql);
        builder.append("\nFROM ").append(fromSql);
        builder.append("\nWHERE ").append(whereSql);
        return builder.toString();
    }

    private String buildUnionAllSubquerySQL(String fromSql, String projectionSql,
            ArrayList<String> partitionedBranchConditions) {
        StringBuilder builder = new StringBuilder();
        for (String partitionedBranchCondition : partitionedBranchConditions) {
            if (builder.length() > 0) {
                builder.append("\nUNION ALL\n");
            }
            builder.append('(').append(buildBranchSelectSQL(fromSql, projectionSql, partitionedBranchCondition))
                    .append(')');
        }
        return builder.toString();
    }

    private String buildFlatCarrierProjectionSQL() {
        StatementBuilder builder = new StatementBuilder();
        for (int i = 0, size = expressions.size(); i < size; i++) {
            builder.appendExceptFirst(", ");
            builder.append(StringUtils.unEnclose(expressions.get(i).getNonAliasExpression().getSQL()))
                    .append(" AS ").append(quoteCarrierAlias(i));
        }
        return builder.toString();
    }

    private String buildProjectionSQL(ArrayList<CarrierProjection> projections) {
        StatementBuilder builder = new StatementBuilder();
        for (CarrierProjection projection : projections) {
            builder.appendExceptFirst(", ");
            builder.append(projection.expressionSql).append(" AS ").append(Parser.quoteIdentifier(projection.alias));
        }
        return builder.toString();
    }

    private String buildQueryFromSQL() {
        ArrayList<TableFilter> orderedTopFilters = new ArrayList<>(topFilters);
        Collections.sort(orderedTopFilters, new Comparator<TableFilter>() {
            @Override
            public int compare(TableFilter left, TableFilter right) {
                return left.getOrderInFrom() > right.getOrderInFrom() ? 1
                        : left.getOrderInFrom() < right.getOrderInFrom() ? -1 : 0;
            }
        });
        // Optimizer reordering can leave topFilters containing both a join root and filters already
        // reachable from that join tree; only real roots should be rendered into the executable FROM SQL.
        HashSet<TableFilter> joinedFilters = new HashSet<>();
        for (TableFilter filter : orderedTopFilters) {
            collectJoinedFilters(filter.getJoin(), joinedFilters);
            collectJoinedFilters(filter.getNestedJoin(), joinedFilters);
        }
        StatementBuilder builder = new StatementBuilder();
        for (TableFilter filter : orderedTopFilters) {
            if (joinedFilters.contains(filter)) {
                continue;
            }
            builder.appendExceptFirst(", ");
            builder.append(buildTableFilterSQL(filter, false));
        }
        return builder.length() == 0 ? null : builder.toString();
    }

    private void collectJoinedFilters(TableFilter filter, HashSet<TableFilter> joinedFilters) {
        while (filter != null) {
            joinedFilters.add(filter);
            collectJoinedFilters(filter.getNestedJoin(), joinedFilters);
            filter = filter.getJoin();
        }
    }

    private boolean isIndexDrivenBranch(Query query) {
        if (!(query instanceof Select)) {
            return false;
        }
        for (TableFilter filter : ((Select) query).filters) {
            if (filter.getIndex() != null && !filter.getIndex().getIndexType().isScan()) {
                return true;
            }
        }
        return false;
    }

    private String buildTableFilterSQL(TableFilter filter, boolean isJoin) {
        StringBuilder builder = new StringBuilder();
        appendTableFilterSQL(builder, filter, isJoin);
        return builder.toString();
    }

    private void appendTableFilterSQL(StringBuilder builder, TableFilter filter, boolean isJoin) {
        if (isJoin) {
            builder.append(filter.isJoinOuter() ? "LEFT OUTER JOIN " : "INNER JOIN ");
        }
        TableFilter nestedJoin = filter.getNestedJoin();
        if (nestedJoin != null) {
            builder.append("(\n");
            TableFilter nested = nestedJoin;
            boolean first = true;
            do {
                if (!first) {
                    builder.append('\n');
                }
                appendTableFilterSQL(builder, nested, !first);
                first = false;
                nested = nested.getJoin();
            } while (nested != null);
            builder.append("\n)");
        } else {
            appendTableReferenceSQL(builder, filter);
        }
        if (isJoin) {
            builder.append(" ON ");
            Expression joinCondition = filter.getJoinCondition();
            builder.append(joinCondition == null ? "1=1" : StringUtils.unEnclose(joinCondition.getSQL()));
        }
        TableFilter join = filter.getJoin();
        if (join != null) {
            builder.append('\n');
            appendTableFilterSQL(builder, join, true);
        }
    }

    private void appendTableReferenceSQL(StringBuilder builder, TableFilter filter) {
        builder.append(filter.getTable().getSQL());
        String alias = filter.getTableAlias();
        if (!alias.equals(filter.getTable().getName())) {
            builder.append(' ').append(Parser.quoteIdentifier(alias));
        }
        IndexHints indexHints = filter.getIndexHints();
        if (indexHints != null) {
            builder.append(" USE INDEX (");
            boolean first = true;
            for (String index : indexHints.getAllowedIndexes()) {
                if (!first) {
                    builder.append(", ");
                } else {
                    first = false;
                }
                builder.append(Parser.quoteIdentifier(index));
            }
            builder.append(')');
        }
    }

    private String buildDerivedTableFromSQL(String unionAllSubquerySql) {
        return "(\n" + StringUtils.indent(unionAllSubquerySql, 4, false) + "\n) "
                + Parser.quoteIdentifier(OR_TO_UNION_OUTER_ALIAS);
    }

    private AggregateRewritePlan analyzeAggregateRewritePlan() {
        AggregateRewritePlan plan = new AggregateRewritePlan();
        if (groupIndex != null) {
            for (int gi : groupIndex) {
                String alias = registerAggregateProjection(plan,
                        StringUtils.unEnclose(expressions.get(gi).getNonAliasExpression().getSQL()));
                if (!plan.groupByAliases.contains(alias)) {
                    plan.groupByAliases.add(alias);
                }
                plan.groupReplacements.put(StringUtils.unEnclose(expressions.get(gi).getNonAliasExpression().getSQL()),
                        Parser.quoteIdentifier(alias));
            }
        }
        for (int i = 0, size = expressions.size(); i < size; i++) {
            if (i == havingIndex) {
                continue;
            }
            Expression expression = expressions.get(i).getNonAliasExpression();
            if (isGroupExpressionIndex(i) || expression.isConstant()) {
                continue;
            }
            if (!(expression instanceof Aggregate)) {
                return null;
            }
            if (!registerAggregateReplacement(plan, (Aggregate) expression)) {
                return null;
            }
        }
        if (!plan.hasAggregates) {
            return null;
        }
        if (plan.projections.isEmpty()) {
            plan.projections.add(new CarrierProjection("1", OR_TO_UNION_COL_PREFIX + "_ROW"));
        }
        return plan;
    }

    private boolean registerAggregateReplacement(AggregateRewritePlan plan, Aggregate aggregate) {
        String aggregateSql = StringUtils.unEnclose(aggregate.getSQL());
        switch (aggregate.getAggregateType()) {
        case COUNT_ALL:
            plan.aggregateReplacements.put(aggregateSql, "COUNT(*)");
            plan.hasAggregates = true;
            return true;
        case COUNT: {
            String alias = registerAggregateProjection(plan,
                    StringUtils.unEnclose(aggregate.getOnExpression().getSQL()));
            StringBuilder replacement = new StringBuilder("COUNT(");
            if (aggregate.isDistinctAggregate()) {
                replacement.append("DISTINCT ");
            }
            replacement.append(Parser.quoteIdentifier(alias)).append(')');
            plan.aggregateReplacements.put(aggregateSql, replacement.toString());
            plan.hasAggregates = true;
            return true;
        }
        default:
            return false;
        }
    }

    private String registerAggregateProjection(AggregateRewritePlan plan, String expressionSql) {
        String alias = plan.projectionAliasesBySql.get(expressionSql);
        if (alias != null) {
            return alias;
        }
        alias = OR_TO_UNION_COL_PREFIX + plan.projections.size();
        plan.projections.add(new CarrierProjection(expressionSql, alias));
        plan.projectionAliasesBySql.put(expressionSql, alias);
        return alias;
    }

    private boolean isGroupExpressionIndex(int index) {
        return groupByExpression != null && index >= 0 && index < groupByExpression.length && groupByExpression[index];
    }

    private String rewriteAggregateCarrierSQL(String sql, AggregateRewritePlan plan) {
        String rewritten = replaceLongestFirst(sql, plan.aggregateReplacements);
        return replaceLongestFirst(rewritten, plan.groupReplacements);
    }

    private String replaceLongestFirst(String sql, HashMap<String, String> replacements) {
        if (replacements.isEmpty()) {
            return sql;
        }
        ArrayList<String> keys = new ArrayList<>(replacements.keySet());
        Collections.sort(keys, new Comparator<String>() {
            @Override
            public int compare(String left, String right) {
                return right.length() - left.length();
            }
        });
        String rewritten = sql;
        for (String key : keys) {
            rewritten = StringUtils.replaceAll(rewritten, key, replacements.get(key));
        }
        return rewritten;
    }

    private String quoteCarrierAlias(int index) {
        return Parser.quoteIdentifier(OR_TO_UNION_COL_PREFIX + index);
    }

    private boolean hasViewOrRecursiveFilter() {
        for (TableFilter filter : filters) {
            if (filter.getTable().isView()) {
                return true;
            }
        }
        return false;
    }

    private boolean usesRowIdExpression() {
        if (sqlStatement != null && sqlStatement.contains(Column.ROWID)) {
            return true;
        }
        if (condition != null && condition.getSQL().contains(Column.ROWID)) {
            return true;
        }
        if (having != null && having.getSQL().contains(Column.ROWID)) {
            return true;
        }
        for (Expression expression : expressions) {
            if (expression.getSQL().contains(Column.ROWID)) {
                return true;
            }
        }
        if (group != null) {
            for (Expression expression : group) {
                if (expression.getSQL().contains(Column.ROWID)) {
                    return true;
                }
            }
        }
        return false;
    }

    private void synchronizeRewrittenParameters() {
        if (rewrittenQuery == null) {
            return;
        }
        ArrayList<Parameter> source = getParameters();
        ArrayList<Parameter> target = rewrittenQuery.getParameters();
        if (source == null || target == null || source.size() != target.size()) {
            return;
        }
        for (int i = 0, size = source.size(); i < size; i++) {
            Parameter from = source.get(i);
            Parameter to = target.get(i);
            to.setValue(from.isValueSet() ? from.getParamValue() : null);
        }
    }

    private void setEvaluatableRecursive(TableFilter f) {
        for (; f != null; f = f.getJoin()) {
            f.setEvaluatable(f, true);
            if (condition != null) {
                condition.setEvaluatable(f, true);
            }
            TableFilter n = f.getNestedJoin();
            if (n != null) {
                setEvaluatableRecursive(n);
            }
            Expression on = f.getJoinCondition();
            if (on != null) {
                if (!on.isEverything(ExpressionVisitor.EVALUATABLE_VISITOR)) {
                    // need to check that all added are bound to a table
                    on = on.optimize(session);
                    if (!f.isJoinOuter() && !f.isJoinOuterIndirect()) {
                        f.removeJoinCondition();
                        addCondition(on);
                    }
                }
            }
            on = f.getFilterCondition();
            if (on != null) {
                if (!on.isEverything(ExpressionVisitor.EVALUATABLE_VISITOR)) {
                    f.removeFilterCondition();
                    addCondition(on);
                }
            }
            // this is only important for subqueries, so they know
            // the result columns are evaluatable
            for (Expression e : expressions) {
                e.setEvaluatable(f, true);
            }
        }
    }

    @Override
    public String getPlanSQL() {
        if (rewrittenQuery != null) {
            synchronizeRewrittenParameters();
            return rewrittenQuery.getPlanSQL();
        }
        // can not use the field sqlStatement because the parameter
        // indexes may be incorrect: ? may be in fact ?2 for a subquery
        // but indexes may be set manually as well
        Expression[] exprList = expressions.toArray(new Expression[0]);
        StatementBuilder buff = new StatementBuilder();
        for (TableFilter f : topFilters) {
            Table t = f.getTable();
            TableView tableView = t.isView() ? (TableView) t : null;
            if (tableView != null && tableView.isRecursive() && tableView.isTableExpression()) {

                if (tableView.isPersistent()) {
                    // skip the generation of plan SQL for this already recursive persistent CTEs,
                    // since using a with statement will re-create the common table expression
                    // views.
                } else {
                    buff.append("WITH RECURSIVE ").append(t.getName()).append('(');
                    buff.resetCount();
                    for (Column c : t.getColumns()) {
                        buff.appendExceptFirst(",");
                        buff.append(c.getName());
                    }
                    buff.append(") AS ").append(t.getSQL()).append("\n");
                }
            }
        }
        buff.resetCount();
        buff.append("SELECT");
        if (distinct) {
            buff.append(" DISTINCT");
        }
        for (int i = 0; i < visibleColumnCount; i++) {
            buff.appendExceptFirst(",");
            buff.append('\n');
            buff.append(StringUtils.indent(exprList[i].getSQL(), 4, false));
        }
        buff.append("\nFROM ");
        TableFilter filter = topTableFilter;
        if (filter != null) {
            buff.resetCount();
            int i = 0;
            do {
                buff.appendExceptFirst("\n");
                buff.append(filter.getPlanSQL(i++ > 0));
                filter = filter.getJoin();
            } while (filter != null);
        } else {
            buff.resetCount();
            int i = 0;
            for (TableFilter f : topFilters) {
                do {
                    buff.appendExceptFirst("\n");
                    buff.append(f.getPlanSQL(i++ > 0));
                    f = f.getJoin();
                } while (f != null);
            }
        }
        if (condition != null) {
            buff.append("\nWHERE ").append(
                    StringUtils.unEnclose(condition.getSQL()));
        }
        if (groupIndex != null) {
            buff.append("\nGROUP BY ");
            buff.resetCount();
            for (int gi : groupIndex) {
                Expression g = exprList[gi];
                g = g.getNonAliasExpression();
                buff.appendExceptFirst(", ");
                buff.append(StringUtils.unEnclose(g.getSQL()));
            }
        }
        if (group != null) {
            buff.append("\nGROUP BY ");
            buff.resetCount();
            for (Expression g : group) {
                buff.appendExceptFirst(", ");
                buff.append(StringUtils.unEnclose(g.getSQL()));
            }
        }
        if (having != null) {
            // could be set in addGlobalCondition
            // in this case the query is not run directly, just getPlanSQL is
            // called
            Expression h = having;
            buff.append("\nHAVING ").append(
                    StringUtils.unEnclose(h.getSQL()));
        } else if (havingIndex >= 0) {
            Expression h = exprList[havingIndex];
            buff.append("\nHAVING ").append(
                    StringUtils.unEnclose(h.getSQL()));
        }
        if (sort != null) {
            buff.append("\nORDER BY ").append(
                    sort.getSQL(exprList, visibleColumnCount));
        }
        if (orderList != null) {
            buff.append("\nORDER BY ");
            buff.resetCount();
            for (SelectOrderBy o : orderList) {
                buff.appendExceptFirst(", ");
                buff.append(StringUtils.unEnclose(o.getSQL()));
            }
        }
        if (limitExpr != null) {
            buff.append("\nLIMIT ").append(
                    StringUtils.unEnclose(limitExpr.getSQL()));
            if (offsetExpr != null) {
                buff.append(" OFFSET ").append(
                        StringUtils.unEnclose(offsetExpr.getSQL()));
            }
        }
        if (sampleSizeExpr != null) {
            buff.append("\nSAMPLE_SIZE ").append(
                    StringUtils.unEnclose(sampleSizeExpr.getSQL()));
        }
        if (isForUpdate) {
            buff.append("\nFOR UPDATE");
        }
        if (isQuickAggregateQuery) {
            buff.append("\n/* direct lookup */");
        }
        if (isDistinctQuery) {
            buff.append("\n/* distinct */");
        }
        if (sortUsingIndex) {
            buff.append("\n/* index sorted */");
        }
        if (isGroupQuery) {
            if (isGroupSortedQuery) {
                buff.append("\n/* group sorted */");
            }
        }
        // buff.append("\n/* cost: " + cost + " */");
        return buff.toString();
    }

    public void setHaving(Expression having) {
        this.having = having;
    }

    public Expression getHaving() {
        return having;
    }

    @Override
    public int getColumnCount() {
        return visibleColumnCount;
    }

    public TableFilter getTopTableFilter() {
        return topTableFilter;
    }

    @Override
    public ArrayList<Expression> getExpressions() {
        return expressions;
    }

    @Override
    public void setForUpdate(boolean b) {
        this.isForUpdate = b;
        if (session.getDatabase().getSettings().selectForUpdateMvcc &&
                session.getDatabase().isMultiVersion()) {
            isForUpdateMvcc = b;
        }
    }

    @Override
    public void mapColumns(ColumnResolver resolver, int level) {
        for (Expression e : expressions) {
            e.mapColumns(resolver, level);
        }
        if (condition != null) {
            condition.mapColumns(resolver, level);
        }
    }

    @Override
    public void setEvaluatable(TableFilter tableFilter, boolean b) {
        for (Expression e : expressions) {
            e.setEvaluatable(tableFilter, b);
        }
        if (condition != null) {
            condition.setEvaluatable(tableFilter, b);
        }
    }

    /**
     * Check if this is an aggregate query with direct lookup, for example a
     * query of the type SELECT COUNT(*) FROM TEST or
     * SELECT MAX(ID) FROM TEST.
     *
     * @return true if a direct lookup is possible
     */
    public boolean isQuickAggregateQuery() {
        return isQuickAggregateQuery;
    }

    @Override
    public void addGlobalCondition(Parameter param, int columnId,
            int comparisonType) {
        addParameter(param);
        Expression comp;
        Expression col = expressions.get(columnId);
        col = col.getNonAliasExpression();
        if (col.isEverything(ExpressionVisitor.QUERY_COMPARABLE_VISITOR)) {
            comp = new Comparison(session, comparisonType, col, param);
        } else {
            // this condition will always evaluate to true, but need to
            // add the parameter, so it can be set later
            comp = new Comparison(session, Comparison.EQUAL_NULL_SAFE, param, param);
        }
        comp = comp.optimize(session);
        boolean addToCondition = true;
        if (isGroupQuery) {
            addToCondition = false;
            for (int i = 0; groupIndex != null && i < groupIndex.length; i++) {
                if (groupIndex[i] == columnId) {
                    addToCondition = true;
                    break;
                }
            }
            if (!addToCondition) {
                if (havingIndex >= 0) {
                    having = expressions.get(havingIndex);
                }
                if (having == null) {
                    having = comp;
                } else {
                    having = new ConditionAndOr(ConditionAndOr.AND, having, comp);
                }
            }
        }
        if (addToCondition) {
            if (condition == null) {
                condition = comp;
            } else {
                condition = new ConditionAndOr(ConditionAndOr.AND, condition, comp);
            }
        }
    }

    @Override
    public void updateAggregate(Session s) {
        for (Expression e : expressions) {
            e.updateAggregate(s);
        }
        if (condition != null) {
            condition.updateAggregate(s);
        }
        if (having != null) {
            having.updateAggregate(s);
        }
    }

    @Override
    public boolean isEverything(ExpressionVisitor visitor) {
        switch (visitor.getType()) {
        case ExpressionVisitor.DETERMINISTIC: {
            if (isForUpdate) {
                return false;
            }
            for (TableFilter f : filters) {
                if (!f.getTable().isDeterministic()) {
                    return false;
                }
            }
            break;
        }
        case ExpressionVisitor.SET_MAX_DATA_MODIFICATION_ID: {
            for (TableFilter f : filters) {
                long m = f.getTable().getMaxDataModificationId();
                visitor.addDataModificationId(m);
            }
            break;
        }
        case ExpressionVisitor.EVALUATABLE: {
            if (!session.getDatabase().getSettings().optimizeEvaluatableSubqueries) {
                return false;
            }
            break;
        }
        case ExpressionVisitor.GET_DEPENDENCIES: {
            for (TableFilter f : filters) {
                Table table = f.getTable();
                visitor.addDependency(table);
                table.addDependencies(visitor.getDependencies());
            }
            break;
        }
        default:
        }
        ExpressionVisitor v2 = visitor.incrementQueryLevel(1);
        boolean result = true;
        for (Expression e : expressions) {
            if (!e.isEverything(v2)) {
                result = false;
                break;
            }
        }
        if (result && condition != null && !condition.isEverything(v2)) {
            result = false;
        }
        if (result && having != null && !having.isEverything(v2)) {
            result = false;
        }
        return result;
    }

    @Override
    public boolean isReadOnly() {
        return isEverything(ExpressionVisitor.READONLY_VISITOR);
    }


    @Override
    public boolean isCacheable() {
        return !isForUpdate;
    }

    @Override
    public int getType() {
        return CommandInterface.SELECT;
    }

    @Override
    public boolean allowGlobalConditions() {
        return offsetExpr == null && (limitExpr == null || sort == null);
    }

    public SortOrder getSortOrder() {
        return sort;
    }

    static boolean isOrToUnionExecution() {
        return Boolean.TRUE.equals(OR_TO_UNION_EXECUTION.get());
    }

    public static void resetOrToUnionDebugStatsForTest() {
        OR_TO_UNION_LAST_DEBUG_STATS.remove();
    }

    public static int getLastOrToUnionPreparedProbeCountForTest() {
        RewriteDebugStats debugStats = OR_TO_UNION_LAST_DEBUG_STATS.get();
        return debugStats == null ? 0 : debugStats.preparedProbeCount;
    }

    public static int getLastOrToUnionDuplicatePrepareCountForTest() {
        RewriteDebugStats debugStats = OR_TO_UNION_LAST_DEBUG_STATS.get();
        return debugStats == null ? 0 : debugStats.duplicatePrepareCount;
    }

    public static int getLastOrToUnionProbeCacheHitsForTest() {
        RewriteDebugStats debugStats = OR_TO_UNION_LAST_DEBUG_STATS.get();
        return debugStats == null ? 0 : debugStats.probeCacheHits;
    }

    public static String[] getLastOrToUnionOrderedBranchesForTest() {
        RewriteDebugStats debugStats = OR_TO_UNION_LAST_DEBUG_STATS.get();
        return debugStats == null || debugStats.orderedBranchConditions == null
                ? null
                : Arrays.copyOf(debugStats.orderedBranchConditions, debugStats.orderedBranchConditions.length);
    }

    /**
     * Lazy execution for this select.
     */
    private abstract class LazyResultSelect extends LazyResult {

        int rowNumber;
        int columnCount;

        LazyResultSelect(Expression[] expressions, int columnCount) {
            super(expressions);
            this.columnCount = columnCount;
            setCurrentRowNumber(0);
        }

        @Override
        public final int getVisibleColumnCount() {
            return visibleColumnCount;
        }

        @Override
        public void close() {
            if (!isClosed()) {
                super.close();
                resetJoinBatchAfterQuery();
            }
        }

        @Override
        public void reset() {
            super.reset();
            resetJoinBatchAfterQuery();
            topTableFilter.reset();
            setCurrentRowNumber(0);
            rowNumber = 0;
        }
    }

    /**
     * Lazy execution for a flat query.
     */
    private final class LazyResultQueryFlat extends LazyResultSelect {

        int sampleSize;

        LazyResultQueryFlat(Expression[] expressions, int sampleSize, int columnCount) {
            super(expressions, columnCount);
            this.sampleSize = sampleSize;
        }

        @Override
        protected Value[] fetchNextRow() {
            while ((sampleSize <= 0 || rowNumber < sampleSize) &&
                    topTableFilter.next()) {
                setCurrentRowNumber(rowNumber + 1);
                if (isConditionMet()) {
                    ++rowNumber;
                    Value[] row = new Value[columnCount];
                    for (int i = 0; i < columnCount; i++) {
                        Expression expr = expressions.get(i);
                        row[i] = expr.getValue(getSession());
                    }
                    return row;
                }
            }
            return null;
        }
    }

    /**
     * Lazy execution for a group sorted query.
     */
    private final class LazyResultGroupSorted extends LazyResultSelect {

        Value[] previousKeyValues;

        LazyResultGroupSorted(Expression[] expressions, int columnCount) {
            super(expressions, columnCount);
            currentGroup = null;
        }

        @Override
        public void reset() {
            super.reset();
            currentGroup = null;
        }

        @Override
        protected Value[] fetchNextRow() {
            while (topTableFilter.next()) {
                setCurrentRowNumber(rowNumber + 1);
                if (isConditionMet()) {
                    rowNumber++;
                    Value[] keyValues = new Value[groupIndex.length];
                    // update group
                    for (int i = 0; i < groupIndex.length; i++) {
                        int idx = groupIndex[i];
                        Expression expr = expressions.get(idx);
                        keyValues[i] = expr.getValue(getSession());
                    }

                    Value[] row = null;
                    if (previousKeyValues == null) {
                        previousKeyValues = keyValues;
                        currentGroup = new HashMap<>();
                    } else if (!Arrays.equals(previousKeyValues, keyValues)) {
                        row = createGroupSortedRow(previousKeyValues, columnCount);
                        previousKeyValues = keyValues;
                        currentGroup = new HashMap<>();
                    }
                    currentGroupRowId++;

                    for (int i = 0; i < columnCount; i++) {
                        if (groupByExpression == null || !groupByExpression[i]) {
                            Expression expr = expressions.get(i);
                            expr.updateAggregate(getSession());
                        }
                    }
                    if (row != null) {
                        return row;
                    }
                }
            }
            Value[] row = null;
            if (previousKeyValues != null) {
                row = createGroupSortedRow(previousKeyValues, columnCount);
                previousKeyValues = null;
            }
            return row;
        }
    }
}
