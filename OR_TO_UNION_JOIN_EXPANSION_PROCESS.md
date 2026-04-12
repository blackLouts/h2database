# OR -> UNION Join Expansion Process

## Background

The existing no-`_ROWID_` rewrite already handled single-table queries by turning a top-level `OR` into mutually exclusive `UNION ALL` branches. The next step was to extend that rewrite to:

- multi-table `INNER JOIN`
- multi-table `LEFT JOIN`
- multi-table `RIGHT JOIN`
- aggregate queries such as `COUNT(*)` / `COUNT(1)`
- `GROUP BY`
- `HAVING`
- `ORDER BY`
- `DISTINCT`
- OR branches that contain `AND`

At the same time, the implementation needed to stay compatible with downstream engines such as Ignite, so the rewrite could not depend on H2-only pseudo columns such as `_ROWID_`.

## Why The Single-Table Design Was Not Enough

In single-table mode, the rewrite logic only had to partition one table scan. In join mode, the semantic unit is no longer a single base-table row. It is the joined row produced by `FROM / JOIN / ON`, and that joined row may include:

- duplicates
- null-extended rows from outer joins
- join predicates that H2 pushes from `ON` into the top-level `WHERE`

That meant the rewrite had to partition result rows at the joined-row level and preserve SQL three-valued logic.

## Final Rewrite Shape

The implementation stays with the no-`_ROWID_` strategy:

- split the target OR into branches
- make later branches mutually exclusive with `NOT COALESCE(previousOr, FALSE)`
- combine branches with `UNION ALL`

For non-aggregate queries, the rewritten query is:

1. a derived table built from `UNION ALL` branches
2. an outer `SELECT` that restores the original visible projection, ordering, distinctness, and limit/offset

For aggregate queries, the rewritten query is:

1. a derived table built from `UNION ALL` branches
2. an outer aggregate select that rebuilds `COUNT`, `GROUP BY`, `HAVING`, and `ORDER BY`

## Key Design Decisions

### 1. Pull One OR Term Out Of A Top-Level AND

After join optimization, H2 often rewrites:

`WHERE branch1 OR branch2`

into something shaped like:

`WHERE joinPredicate AND (branch1 OR branch2)`

The original implementation only handled `condition` whose root node was `OR`, so join queries were skipped. The fix was to analyze the top-level conjunction:

- flatten top-level `AND`
- locate exactly one `OR` term
- keep the remaining conjuncts as invariant predicates
- attach those invariant predicates to every rewritten branch

This intentionally stops short of full DNF expansion. It supports the join-driven shape we actually need without exploding more general boolean expressions.

### 2. Rebuild FROM Using Only Real Join Roots

Using `topFilters` directly was wrong after optimizer reordering. In join queries, `topFilters` may contain:

- a real join root
- plus filters already reachable from that join root

Rendering all of them duplicated table references and produced invalid SQL. The fix was to collect filters already reachable through `join` / `nestedJoin` chains and only emit real roots into the executable `FROM` clause.

### 3. Keep `_ROWID_` Out Of The Design

No branch identity column, pseudo column, or H2-specific carrier was introduced. The carrier remains plain SQL projection columns, so the generated SQL stays portable enough for downstream consumers such as Ignite.

### 4. Preserve SQL Three-Valued Logic

Mutual exclusion is implemented as:

`branchN AND NOT COALESCE(previousOr, FALSE)`

instead of:

`branchN AND NOT previousOr`

This is required because `previousOr` may evaluate to `NULL`, and `NULL` must be treated as “no prior branch matched TRUE”.

## Implementation Summary

### [Select.java](D:/workspace/h2database/h2/src/main/org/h2/command/dml/Select.java)

- Added join-aware OR analysis through `OrRewriteAnalysis`.
- Added `flattenAndConjuncts(...)` and `buildAndConditionSql(...)`.
- Changed rewrite eligibility from “root node must be OR” to “top-level AND may contain one OR term plus invariant conjuncts”.
- Fixed executable `FROM` reconstruction by emitting only join roots.
- Kept the existing direct rewritten-query execution path.
- Preserved strict cost gating: rewritten query is used only when `rewrittenCost < originalCost`.

### [Aggregate.java](D:/workspace/h2database/h2/src/main/org/h2/expression/Aggregate.java)

- Added lightweight aggregate metadata getters so the carrier rewrite can rebuild outer aggregate SQL without depending on parser-private details.

### [TestOptimizations.java](D:/workspace/h2database/h2/src/test/org/h2/test/db/TestOptimizations.java)

- Added join-focused regression coverage.
- Updated join fixtures to include indexed and non-indexed cases.
- Added `ANALYZE` to the join fixture setup so cost-based decisions are stable enough for targeted regression tests.

## FlatUnionMode vs CarrierSubqueryMode

The implementation still follows the two-mode design:

- FlatUnionMode behavior for non-aggregate queries
- CarrierSubqueryMode behavior for aggregate queries

In practice, both are backed by the same mutually-exclusive `UNION ALL` branch builder. The difference is only how the outer query is reconstructed:

- visible projection for flat queries
- aggregate reconstruction for grouped/aggregate queries

## Why This Is More Suitable For Ignite

The rewritten SQL now avoids:

- `_ROWID_`
- H2 pseudo columns
- vendor-specific row identity assumptions

That makes the generated SQL structurally closer to portable SQL that Ignite can consume. The implementation still only changes H2 core in this repository. Ignite code under `D:\workspace\ignite\modules\core` was reviewed as a compatibility constraint, but no Ignite-side AST/splitter changes were made in this task.

## Remaining Ignite Risk

The generated SQL may still introduce derived tables in aggregate cases. If this rewrite is later enabled inside Ignite’s indexing path, Ignite-side logic still needs validation for:

- subquery detection
- parameter index mapping
- replicated/partitioned query flags

So:

- non-aggregate join rewrites are the safest path for downstream reuse
- aggregate carrier rewrites are compatible in SQL shape, but still need Ignite-side verification before being treated as production-ready there

## Cost Gating

The final rule remains strict:

- prepare the original executable SQL
- prepare the rewritten executable SQL
- compare `getCost()`
- use the rewrite only if the rewritten cost is strictly lower

Extra safety remains in place:

- branch count cap
- branch preparation must succeed
- at least one branch must be index-driven

## Tests Added

Join regressions now cover:

- inner join rewrite
- left join rewrite
- right join rewrite
- branch with `AND`
- hidden `ORDER BY` expression
- `DISTINCT`
- `COUNT(1)`
- `GROUP BY + HAVING + ORDER BY`
- parameters
- `NULL` / three-valued logic
- lower-cost requirement
- trigger-once behavior

## Validation Performed

### Compiled

- `Select.java`
- `Query.java`
- `SelectUnion.java`
- `Aggregate.java`
- `TestOptimizations.java`

### Smoke Verification

Executed a dedicated JDBC smoke harness that validates:

- inner / left / right join rewrites
- aggregate and grouped rewrites
- parameter synchronization
- hidden order column handling
- `NULL` semantics
- cost gating
- trigger firing exactly once

Result: `OK`

### Full Test Entry

Running `org.h2.test.db.TestOptimizations` directly in the temporary classpath still fails because the ad-hoc test launch environment is missing `org.h2.test.synth.TestDiskFull`. That is an existing local test-runtime issue, not a regression introduced by this rewrite.

## Current Supported Boundary

Supported:

- `INNER JOIN`
- `LEFT JOIN`
- `RIGHT JOIN` after H2 normalization
- one top-level OR term, optionally wrapped inside a top-level conjunction
- branch-local `AND`
- `COUNT(*)` / `COUNT(1)`
- `GROUP BY`
- `HAVING`
- `ORDER BY`
- `DISTINCT`

Still intentionally not supported:

- multiple independent top-level OR conjuncts
- full boolean distribution / generic DNF expansion
- `FULL OUTER JOIN`
- views / recursive tables
- `FOR UPDATE`
- `SAMPLE_SIZE`
- wider aggregate families beyond the currently reconstructed count-based path

## Main Tradeoff

The implementation stays conservative. It extends rewrite coverage enough to handle join-heavy and grouped cases, but it still refuses rewrites unless:

- the boolean shape is tractable
- the generated SQL prepares cleanly
- the rewritten plan is genuinely cheaper

That keeps the optimization useful without turning it into an overly aggressive SQL rewriter.
