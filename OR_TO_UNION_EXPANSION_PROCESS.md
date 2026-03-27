# OR_TO_UNION 扩展实现过程记录

## 1. 需求背景

当前仓库里已经有一版 `OR -> UNION` 的原型实现，但它只覆盖了非常保守的简单单表查询：

- 顶层 `WHERE` 是 `OR`
- 无聚合
- 无 `GROUP BY`
- 无 `HAVING`
- 无 `ORDER BY`
- 无隐藏表达式

这次扩展的目标是在仍然限定“单表查询”的前提下，把可改写范围放宽到：

- `COUNT(*)` / `COUNT(1)`
- `GROUP BY`
- `HAVING`
- `ORDER BY`
- 顶层 OR 的 branch 中包含 AND，例如：
  `SELECT count(1) FROM test WHERE (a = 1 AND b = 2) OR c = 3`

同时需要满足一个更严格的条件：

- 改写后的 SQL 只有在 cost 严格优于原 SQL 时才允许启用

## 2. 原有实现边界

原实现的核心做法是：

- 将顶层 OR 拆成多个 branch
- 为每个 branch 直接构造一个完整 `SELECT ... WHERE branch`
- 再用顶层 `UNION` 把这些 branch 查询拼起来

这个方案在简单 `SELECT * FROM t WHERE a = 1 OR b = 2` 上可以工作，但它不适合扩展到聚合和更复杂的外层语义，原因有两个：

1. 它本质上是在“结果行层”做 `UNION`
2. `UNION` 的去重粒度是投影结果，不是物理行身份

因此，一旦扩展到聚合或重复物理行场景，就会出现语义风险。

## 3. 这次扩展的语义范围

本次实现支持：

- 单表查询
- 顶层 `WHERE` 根节点是 `OR`
- branch 内允许包含 `AND`
- `COUNT(*)` / `COUNT(1)` 等聚合
- `GROUP BY`
- `HAVING`
- `ORDER BY`
- `ORDER BY` 使用隐藏表达式
- 参数化查询

本次仍然不支持：

- join
- nested join
- view
- `FOR UPDATE`
- `SAMPLE_SIZE`
- 非顶层 OR 的分配律展开，例如 `(A OR B) AND C`

## 4. 为什么采用 `_ROWID_ IN (subquery union ...)`

这次没有继续沿用“最终结果行直接 UNION”的方案，而是改成“行身份集合 rewrite”。

推荐形态如下：

原始：

```sql
SELECT ...
FROM test
WHERE (a = 1 AND b = 2) OR c = 3
GROUP BY ...
HAVING ...
ORDER BY ...
```

改写后：

```sql
SELECT ...
FROM test
WHERE test._ROWID_ IN (
    (SELECT test._ROWID_ FROM test WHERE a = 1 AND b = 2)
    UNION
    (SELECT test._ROWID_ FROM test WHERE c = 3)
)
GROUP BY ...
HAVING ...
ORDER BY ...
```

这样做的原因是：

1. OR 的语义是“同一物理行只保留一次”
2. `_ROWID_` 可以稳定表示单表场景下的物理行身份
3. 外层查询结构保持不变，聚合、分组、排序、having 仍在原始语义层完成
4. branch 内的 AND 不需要特殊变换，直接原样保留

## 5. 关键语义保证点

### 5.1 不对最终结果行做 UNION

如果直接对最终投影做 `UNION`，两条物理行只要投影值相同，就可能被错误合并。

这次改成先 union `_ROWID_`，再回到原表做外层查询，避免了这个问题。

### 5.2 重复物理行不会被错误丢失

测试里专门放入了两条值完全相同的记录：

- `(1, 2, 3, 'dup')`
- `(1, 2, 3, 'dup')`

在条件 `(a = 1 AND b = 2) OR c = 3` 下，最终结果仍然保留两行，`COUNT(*)` 结果正确。

### 5.3 外层复杂语义保持在原始查询层

`GROUP BY` / `HAVING` / `ORDER BY` 不在 branch 层重建，而是在外层 rewritten select 保持原样。

这保证了：

- 结果集形态不变
- 聚合行为不变
- hidden order expressions 仍然可用

### 5.4 trigger 不会重复触发

此前已经修过 rewritten query 的 direct execution path。这次扩展保留了那套机制：

- 外层 wrapper `Select` 负责一次性进入 rewrite 执行路径
- 内层 rewritten query 走 direct path
- union branch 不再重复走 `Query.query()` 的包装逻辑

这样 `BEFORE SELECT` trigger 仍只触发一次。

## 6. cost gating 设计

这次实现里，rewrite 不再只看“语义能否改写”，而是必须满足性能 gating：

1. 先构造完整的原始 outer SQL
2. 再构造完整的 rewritten outer SQL
3. 分别通过 `prepareQuery(...)` 得到真实 `Query`
4. 比较 `rewrittenQuery.getCost()` 和 `originalQuery.getCost()`
5. 只有 `rewrittenCost < originalCost` 时才允许 rewrite

除了这一层，我还加了一层更稳的保护：

- 每个 branch 必须实际命中非 scan 索引

原因是仅依赖 `_ROWID_ IN (subquery)` 的整体 cost，在“无索引、全部 table scan”的场景里会偏乐观，可能误判为值得 rewrite。  
加入 branch index gate 后：

- 有明确索引收益时才 rewrite
- 无索引场景即使 cost 估计有偏差，也不会误启用 rewrite

## 7. 代码修改点

### 7.1 `h2/src/main/org/h2/command/dml/Select.java`

这里是本次扩展的核心。

主要修改：

- `rewrittenQuery` 从固定 `SelectUnion` 改回通用 `Query`
  因为新的 rewritten 结果是“外层 Select + 子查询 UNION”，顶层不再必然是 `SelectUnion`
- `tryRewriteOrToUnion()` 重写为：
  - 检查单表 / 顶层 OR / rowid 可用 / readonly / query-comparable
  - flatten 顶层 OR branch
  - 为每个 branch 构造 rowid branch SQL
  - 要求每个 branch 实际命中非 scan 索引
  - 构造完整 original SQL 与 rewritten SQL
  - 使用真实 `getCost()` 严格比较
- 新增 executable SQL builder：
  - `buildExecutableSelectSQL(...)`
  - `appendGroupBySQL(...)`
  - `appendHavingSQL(...)`
  - `appendOrderSQL(...)`
  - `appendLimitOffsetSQL(...)`
  - `buildRowIdUnionSQL(...)`
  - `buildRowIdUnionBranchSQL(...)`
  - `buildRowIdWhereSQL(...)`
  - `buildRowIdExpression(...)`
  - `buildFromSQL(...)`
- 新增 `isIndexDrivenBranch(...)`

### 7.2 `h2/src/main/org/h2/command/dml/Query.java`

保留并继续使用：

- `queryWithoutCacheDirect(...)`

它是 rewritten 执行路径的底层支撑，用来绕过重复的 trigger / cache 包装。

### 7.3 `h2/src/main/org/h2/command/dml/SelectUnion.java`

保留并继续使用：

- `queryBranch(...)`

它会在 OR rewrite 执行上下文中，让 union 左右分支走 direct path，避免重复包装。

## 8. 测试设计与新增用例

在 `h2/src/test/org/h2/test/db/TestOptimizations.java` 中新增或扩展了这些测试：

- `testConvertOrToUnionCountAndBranch()`
  覆盖 `COUNT(1)` 与 branch 内 AND

- `testConvertOrToUnionGroupHavingOrder()`
  覆盖 `GROUP BY + HAVING + ORDER BY`

- `testConvertOrToUnionOrderByHiddenColumn()`
  覆盖 `ORDER BY` 使用隐藏列，验证 select list 不会错误泄漏隐藏表达式

- `testConvertOrToUnionDuplicatePhysicalRows()`
  覆盖重复物理行语义

- `testConvertOrToUnionParameters()`
  覆盖参数绑定与参数同步

- `testConvertOrToUnionRequiresLowerCost()`
  覆盖 cost gating，验证无索引场景不应 rewrite

- `testConvertOrToUnionTriggerOnce()`
  保持现有 trigger once 语义不回退

## 9. 实际验证结果

### 9.1 增量编译

使用现有 `temp` 编译产物做了增量编译：

- `Query.java`
- `Select.java`
- `SelectUnion.java`
- `TestOptimizations.java`

编译通过。

### 9.2 最小 JDBC smoke test

额外做了一个最小 JDBC smoke test，验证以下行为：

1. `SELECT COUNT(1) ... WHERE (a = 1 AND b = 2) OR c = 3`
   的 `EXPLAIN PLAN` 中出现 `UNION`
2. 分支命中 `IDX_TEST_AB` 和 `IDX_TEST_C`
3. 外层 rewritten plan 使用 `_ROWID_ IN (...)`
4. count 结果正确
5. `GROUP BY + HAVING + ORDER BY` 结果正确
6. `ORDER BY` 使用隐藏列时，结果集列数仍然正确
7. 重复物理行没有被丢失
8. 参数化查询结果正确
9. trigger 只触发一次
10. 无索引场景中 `EXPLAIN PLAN` 不出现 `UNION`

smoke test 通过。

## 10. 当前仍未支持的边界

这次实现仍然保留了这些边界：

- 不支持 join / nested join
- 不支持 view
- 不支持 `FOR UPDATE`
- 不支持 `SAMPLE_SIZE`
- 不支持把 `(A OR B) AND C` 自动改写成 `(A AND C) OR (B AND C)`
- 当前 rewrite 依赖 `_ROWID_`，因此只适用于 rowid 可用的单表场景

## 11. 关键判断与取舍

### 11.1 `rewrittenQuery` 重新泛化为 `Query`

之前简单版实现里，rewritten 顶层通常是 `SelectUnion`。  
这次改成“外层 Select + 子查询 UNION”后，顶层 rewritten query 不再一定是 union，所以把字段类型收回到 `Query` 更合理。

### 11.2 不能只看 rewritten outer query 的 cost

实际验证时发现：

- 在无索引场景下，仅靠完整 rewritten SQL 的 `getCost()` 有时会偏乐观

所以最终加入了 branch index gate，作为额外的保守条件。

### 11.3 builder 必须显式区分 visible / hidden expressions

旧实现里通过 `visibleColumnCount == expressions.size()` 回避了隐藏列表达式问题。  
这次扩展到 `ORDER BY` / `HAVING` 后，这种前提不成立了，所以必须显式按：

- `visibleColumnCount` 输出最终 select list
- `expressions` 全量数组输出 `ORDER BY` / `HAVING`

### 11.4 保守优先

这次没有继续扩大到所有逻辑等价变换，而是优先保证：

- 语义正确
- rewrite 条件清晰
- performance gate 可控

后续如果还要继续扩展，比较自然的下一步是：

- 支持 `(A OR B) AND C` 的受控分配律改写
- 继续细化 rewritten query 的 cost 模型
- 研究 `_ROWID_ IN (...)` 之外的更强执行形态
