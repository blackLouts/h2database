# OR -> UNION No-ROWID Rewrite

## Background

The previous expansion plan used `_ROWID_ IN (subquery UNION ...)` to preserve OR semantics for:

- aggregates such as `COUNT(*)` / `COUNT(1)`
- `GROUP BY`
- `HAVING`
- `ORDER BY`
- top-level OR branches that contain AND

That approach is semantically sound inside H2, but `_ROWID_` is an H2-specific pseudo column. When the same package is reused by another database engine or dialect layer, such as Ignite, `_ROWID_` may not exist and the rewritten SQL can fail at parse time or execution time.

The rewrite therefore needed to be redesigned so that it:

- does not rely on `_ROWID_`
- does not rely on any vendor-specific pseudo column
- still preserves duplicate physical row semantics
- still supports the expanded single-table semantic scope
- still only activates when the rewritten query has strictly lower cost

## Original Limits

Before this change, the OR -> UNION work already had these boundaries:

- single-table only
- top-level OR only
- no join / nested join / view
- rewritten query execution had to avoid duplicated trigger/cache wrapping

The `_ROWID_` version extended semantic coverage, but it was not portable enough for downstream reuse.

## New Strategy

The rewrite now uses `UNION ALL + mutually exclusive branch predicates`.

For a top-level OR condition:

`B1 OR B2 OR B3 ...`

it is rewritten into branch predicates:

- `P1 = B1`
- `P2 = B2 AND NOT COALESCE(B1, FALSE)`
- `P3 = B3 AND NOT COALESCE(B1 OR B2, FALSE)`
- `...`

The rewritten data source becomes:

```sql
(
    SELECT <all physical columns> FROM T WHERE P1
    UNION ALL
    SELECT <all physical columns> FROM T WHERE P2
    UNION ALL
    ...
) alias
```

The outer query keeps the original projection and higher-level semantics:

```sql
SELECT ...
FROM (
    <partitioned branch union-all subquery>
) t
[GROUP BY ...]
[HAVING ...]
[ORDER BY ...]
```

## Why This Works

### 1. No `_ROWID_`

The rewritten SQL is standard SQL shape:

- derived table
- `UNION ALL`
- boolean predicates

There is no dependency on `_ROWID_` or any other vendor pseudo column.

### 2. Duplicate Physical Rows Stay Correct

Directly rewriting result rows with `UNION` is unsafe because `UNION` removes duplicate result values.

This implementation uses `UNION ALL`, but only after partitioning branch predicates so that one physical row can match at most one rewritten branch. That preserves the original OR semantics without accidental deduplication of identical rows.

### 3. SQL Three-Valued Logic Is Preserved

A later branch cannot simply use:

```sql
Bi AND NOT(previousOr)
```

because if `previousOr` is `NULL`, `NOT(previousOr)` is also `NULL`, which may incorrectly suppress rows that should still be accepted by the current branch.

The rewrite therefore uses:

```sql
Bi AND NOT COALESCE(previousOr, FALSE)
```

This treats `NULL` as "no earlier branch definitely matched TRUE", which matches the intended partitioning rule for OR evaluation.

## Code Changes

### `h2/src/main/org/h2/command/dml/Select.java`

Main changes:

- kept `rewrittenQuery` as a generic `Query`
- kept the direct rewritten execution path
- replaced `_ROWID_` rewrite generation with a derived-table `UNION ALL` builder
- added branch partitioning with `NOT COALESCE(previousOr, FALSE)`
- added explicit full base-column projection for branch subqueries
- added rewritten SQL cost comparison against the original SQL
- kept rewrite activation strict: `rewrittenCost < originalCost`
- required every branch plan to be index-driven before allowing rewrite
- rejected queries that explicitly reference `_ROWID_`, to avoid mixing user `_ROWID_` semantics with the portable rewrite path

Important helpers:

- `tryRewriteOrToUnion()`
- `buildExecutableSelectSQL(...)`
- `buildPartitionedBranchCondition(...)`
- `buildBranchSelectSQL(...)`
- `buildUnionAllSubquerySQL(...)`
- `buildBaseProjectionSQL(...)`
- `buildBaseFromSQL(...)`
- `buildDerivedTableFromSQL(...)`
- `isIndexDrivenBranch(...)`
- `synchronizeRewrittenParameters()`

### `h2/src/main/org/h2/command/dml/Query.java`

Retained `queryWithoutCacheDirect(...)` so rewritten execution can bypass the extra wrapper path that previously caused trigger/cache duplication.

### `h2/src/main/org/h2/command/dml/SelectUnion.java`

Retained the direct branch execution path for rewrite mode by routing branch queries through `queryWithoutCacheDirect(...)` when OR-to-UNION execution is active.

### `h2/src/test/org/h2/test/db/TestOptimizations.java`

Added and updated regression coverage for:

- basic OR -> UNION rewrite
- `COUNT(1)` with `(A AND B) OR C`
- `GROUP BY + HAVING + ORDER BY`
- `ORDER BY` on hidden expressions
- duplicate physical row preservation
- parameterized predicates
- `NULL` three-valued logic semantics
- cost gating
- trigger firing once

The explain-plan assertions were also tightened so the rewritten plan must not contain `_ROWID_`.

## Cost Gating

The rewrite is not enabled merely because a query is rewritable.

The final rule is:

- build an executable SQL form of the original query
- build an executable SQL form of the rewritten query
- prepare both queries
- compare their real `getCost()` values
- enable rewrite only if `rewrittenCost < originalCost`

There is also an additional protection:

- each rewritten branch must be index-driven

This avoids enabling rewrite in cases where the branch split is syntactically valid but not actually beneficial.

## Verification

### Incremental Compile

Compiled successfully:

- `h2/src/main/org/h2/command/dml/Query.java`
- `h2/src/main/org/h2/command/dml/Select.java`
- `h2/src/main/org/h2/command/dml/SelectUnion.java`
- `h2/src/test/org/h2/test/db/TestOptimizations.java`

### Targeted JDBC Smoke Validation

A temporary JDBC harness was used to validate:

- base OR -> UNION rewrite still occurs
- explain plans no longer contain `_ROWID_`
- `COUNT(1)` with `(A AND B) OR C` returns correct results
- `GROUP BY + HAVING + ORDER BY` stays correct
- hidden `ORDER BY` expressions do not leak into result columns
- duplicate identical rows are not lost
- parameter binding remains aligned
- `NULL` branch semantics are preserved
- rewrite is skipped when cost is not lower
- `BEFORE SELECT` trigger still fires only once

The targeted smoke run completed successfully.

### Full Test Class

Running `org.h2.test.db.TestOptimizations` directly from the incremental `temp` output was not usable as a final signal, because that ad-hoc classpath did not contain all test dependencies and failed with a missing `org.h2.test.synth.TestDiskFull` class before the test body ran.

## Remaining Boundaries

This change still intentionally does not support:

- join / nested join / view
- non-top-level OR rewrites that require distributive expansion
- `FOR UPDATE`
- `SAMPLE_SIZE`
- other multi-table or dialect-specific rewrite cases

The scope remains:

- single-table only
- top-level OR only
- branch internals may contain AND and other readonly/query-comparable predicates

## Key Tradeoffs

The `_ROWID_` approach was simpler for row identity, but it was not portable enough.

The new `UNION ALL + branch partitioning` approach is more complex because it must:

- project full base columns into a derived table
- preserve visible-vs-hidden expression behavior
- handle SQL three-valued logic explicitly
- compare final rewritten cost against the original plan

That added complexity is justified because it removes the pseudo-column dependency while preserving the expanded semantic range and keeping performance gating conservative.
